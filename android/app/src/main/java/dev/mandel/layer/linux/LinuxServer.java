package dev.mandel.layer.linux;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import dev.mandel.layer.client.linux.ILayerLinux;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * Holds the phone's one Linux machine. Runs as the shell user, which may start
 * virtual machines, in a process of its own: a machine ends with the process
 * that started it, so an update of Layer or of an app using it ends no work.
 *
 * Layer reaches it by binder (LinuxService checks who's asking). The shell
 * user, and so an agent that the owner let in through Remote Agent Access, can
 * also run this class as a command: see {@link #command}.
 */
public final class LinuxServer extends ILayerLinux.Stub {
    static final int VERSION = 6;
    static final String AUTHORITY = "dev.mandel.layer.linux";
    private static final String SOCKET = "layer-linux";
    private static final File HOME = new File("/data/local/tmp/layer-linux");
    private static final String VM = "android.system.virtualmachine.VirtualMachine";
    private static final int AGENT_PORT = 7001;
    private static final long MEMORY = 3L << 30;
    private static final long IDLE_MS = 10 * 60_000;
    private static final long JOBS_MS = 3 * 3600_000;

    private final Context ctx;
    private final Object machine = new Object();
    private volatile Object vm;
    private boolean stopping;
    // Bound stuck connectVsock calls too. They have no fd to shut down yet.
    private final ThreadPoolExecutor controls = new ThreadPoolExecutor(
            0, 16, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
    private FileLock lock;
    private RandomAccessFile lockFile;
    private volatile int busy;
    private long idleSince = SystemClock.elapsedRealtime();
    private volatile String note = "";

    private LinuxServer(Context ctx) { this.ctx = ctx; }

    // ---- starting ----

    public static void main(String[] args) throws Exception {
        if (args.length > 0) System.exit(command(args));
        LocalServerSocket door;
        try {
            door = new LocalServerSocket(SOCKET);
        } catch (IOException e) {
            // One is running already; have it introduce itself again.
            System.exit(command(new String[] {"introduce"}));
            return;
        }
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Context system = (Context) at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null));
        LinuxServer s = new LinuxServer(new ContextWrapper(system) {
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public Context getApplicationContext() { return this; }
            @Override public File getDataDir() { return new File(HOME, "state"); }
            @Override public File getFilesDir() { return new File(HOME, "state/files"); }
            @Override public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build();
            }
        });
        try { s.introduce(); } catch (Exception e) { log("introduce: " + e); }
        new Thread(() -> s.serve(door), "door").start();
        new Thread(s::watchIdle, "idle").start();
        log("ready");
        Looper.loop();
    }

    private static void log(String s) { System.out.println(new java.util.Date() + " " + s); System.out.flush(); }

    /** Gives Layer our binder by calling its provider, as `content call` would. */
    private void introduce() throws Exception { notifyLayer("server"); }

    private void notifyLayer(String method) throws Exception {
        Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        IBinder token = new Binder();
        Object holder = am.getClass().getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(am, AUTHORITY, 0, token, "linux");
        if (holder == null) throw new IllegalStateException("Layer isn't installed");
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            Bundle b = new Bundle();
            b.putBinder("server", this);
            b.putInt("version", VERSION);
            provider.getClass().getMethod("call", AttributionSource.class, String.class, String.class, String.class, Bundle.class)
                    .invoke(provider, ctx.getAttributionSource(), AUTHORITY, method, null, b);
        } finally {
            am.getClass().getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class).invoke(am, AUTHORITY, token, 0);
        }
    }

    /** Only Layer has our binder, and it decides who may use it. */
    private long enter() {
        String[] pkgs = ((ContextWrapper) ctx).getBaseContext().getPackageManager().getPackagesForUid(Binder.getCallingUid());
        if (Binder.getCallingUid() != android.os.Process.myUid() && (pkgs == null || !java.util.Arrays.asList(pkgs).contains("dev.mandel.layer"))) {
            throw new SecurityException("only Layer may call");
        }
        return Binder.clearCallingIdentity();
    }

    // ---- the machine ----

    private static Object call(Object o, String name, Object... args) throws Exception {
        for (Method m : o.getClass().getMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
            try {
                return m.invoke(o, args);
            } catch (IllegalArgumentException e) {
                // another overload
            } catch (InvocationTargetException e) {
                throw new IOException(name + ": " + e.getCause(), e.getCause());
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static Object make(String cls) throws Exception { return Class.forName(VM + cls).getConstructor().newInstance(); }

    static boolean installed() { return new File(HOME, "ready").exists() && new File(HOME, "disk.img").exists(); }

    private boolean running() {
        try {
            return vm != null && (Integer) call(vm, "getStatus") == 1;
        } catch (Exception e) {
            return false;
        }
    }

    /** Starts the machine unless it's up, and waits until it answers. */
    private void up() throws Exception {
        synchronized (machine) {
            while (stopping) machine.wait();
            if (running()) return;
            if (!installed()) throw new IOException("Linux isn't installed on this phone");
            // Two machines on one disk ruin it. Nothing below runs without this lock, whoever started us.
            if (lock == null || !lock.isValid()) {
                lockFile = new RandomAccessFile(new File(HOME, "disk.lock"), "rw");
                lock = lockFile.getChannel().tryLock();
                if (lock == null) throw new IOException("another process is using Linux's disk");
            }
            long t = SystemClock.elapsedRealtime();
            delete(new File(HOME, "state")); // left from the last time, it stops a new one being made
            new File(HOME, "state/files").mkdirs();
            Object image = make("CustomImageConfig$Builder");
            call(image, "setName", "layer-linux");
            call(image, "setKernelPath", new File(HOME, "kernel").getPath());
            call(image, "setInitrdPath", new File(HOME, "initrd").getPath());
            for (String p : "root=/dev/vda rw console=hvc0 loglevel=3 net.ifnames=0 systemd.firstboot=off quiet".split(" ")) call(image, "addParam", p);
            Class<?> disk = Class.forName(VM + "CustomImageConfig$Disk");
            call(image, "addDisk", disk.getMethod("RWDisk", String.class).invoke(null, new File(HOME, "disk.img").getPath()));
            // Without a display Android starts a cut-down machine that can't have a network.
            Object display = make("CustomImageConfig$DisplayConfig$Builder");
            call(display, "setWidth", 1280);
            call(display, "setHeight", 800);
            call(display, "setHorizontalDpi", 160);
            call(display, "setVerticalDpi", 160);
            call(display, "setRefreshRate", 30);
            call(image, "setDisplayConfig", call(display, "build"));
            Object gpu = make("CustomImageConfig$GpuConfig$Builder");
            call(gpu, "setBackend", "2d");
            call(image, "setGpuConfig", call(gpu, "build"));
            call(image, "useNetwork", true);
            call(image, "useAutoMemoryBalloon", true);
            Object config = Class.forName(VM + "Config$Builder").getConstructor(Context.class).newInstance(ctx);
            call(config, "setCustomImageConfig", call(image, "build"));
            call(config, "setProtectedVm", false);
            call(config, "setMemoryBytes", MEMORY);
            call(config, "setCpuTopology", 1); // as many as the phone has
            call(config, "setDebugLevel", 1);
            call(config, "setVmOutputCaptured", true);
            Object manager = Class.forName(VM + "Manager").getConstructor(Context.class).newInstance(ctx);
            Object made = call(manager, "create", "layer-linux", call(config, "build"));
            call(made, "run");
            vm = made;
            keep((InputStream) call(made, "getConsoleOutput"), "console.log");
            keep((InputStream) call(made, "getLogOutput"), "vm.log");
            idleSince = SystemClock.elapsedRealtime();
            while (true) {
                if (!running()) throw new IOException("Linux stopped while starting; see " + HOME + "/vm.log");
                try {
                    ask(new JSONObject().put("op", "clock").put("ms", System.currentTimeMillis()));
                    break;
                } catch (Exception e) {
                    if (SystemClock.elapsedRealtime() - t > 60_000) {
                        call(made, "stop");
                        throw new IOException("Linux didn't answer within a minute: " + e.getMessage());
                    }
                    SystemClock.sleep(100);
                }
            }
            refresh();
            log("up in " + (SystemClock.elapsedRealtime() - t) + " ms");
        }
    }

    private static final String[] FILES = {"agent.py", "provision.sh", "web.js"};

    /** Gives Linux this Layer's copy of the files that run in it, if it has others. */
    private void refresh() throws Exception {
        java.security.MessageDigest ours = java.security.MessageDigest.getInstance("SHA-256");
        JSONObject files = new JSONObject();
        for (String f : FILES) {
            try (InputStream in = LinuxServer.class.getResourceAsStream("/assets/linux/" + f)) {
                if (in == null) return; // not run from Layer's package
                byte[] b = in.readAllBytes();
                ours.update(b);
                files.put(f, new String(b, StandardCharsets.UTF_8));
            }
        }
        String want = String.format("%064x", new java.math.BigInteger(1, ours.digest()));
        if (ask(new JSONObject().put("op", "version")).getString("version").equals(want)) return;
        ask(new JSONObject().put("op", "update").put("files", files));
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100);
            try {
                if (ask(new JSONObject().put("op", "version")).getString("version").equals(want)) { log("updated what runs in Linux"); return; }
            } catch (Exception e) {
                // restarting
            }
        }
        throw new IOException("Linux didn't come back after an update");
    }

    private static void keep(InputStream in, String name) {
        Thread t = new Thread(() -> {
            try (in; OutputStream out = new FileOutputStream(new File(HOME, name))) {
                byte[] b = new byte[8192];
                long total = 0;
                for (int n; (n = in.read(b)) > 0; total += n) if (total < 1 << 20) out.write(b, 0, n);
            } catch (IOException e) {
                log(name + ": " + e);
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    private static void delete(File f) {
        File[] in = f.listFiles();
        if (in != null) for (File x : in) delete(x);
        f.delete();
    }

    private void watchIdle() {
        while (true) {
            SystemClock.sleep(15_000);
            Object target;
            long since;
            synchronized (machine) {
                if (stopping || busy > 0 || !running() || SystemClock.elapsedRealtime() - idleSince < IDLE_MS) continue;
                target = vm;
                since = idleSince;
            }
            if (!provisioned()) continue;
            try {
                // Something left going in the background is work too, up to a point.
                if (SystemClock.elapsedRealtime() - since < JOBS_MS
                        && ask(new JSONObject().put("op", "status")).optInt("jobs") > 0) continue;
                off(target, since);
            } catch (Exception e) {
                log("idle: " + e);
            }
        }
    }

    /** A manual shutdown doesn't depend on an idle snapshot. */
    private void off() throws Exception { off(null, 0); }

    private void off(Object target, long since) throws Exception {
        synchronized (machine) {
            while (stopping) machine.wait();
            if (target != null && (vm != target || busy > 0 || idleSince != since)) return;
            if (!running()) return;
            stopping = true; // reserve shutdown against up() while the monitor is released
        }
        try {
            ask(new JSONObject().put("op", "off"));
            for (int i = 0; i < 100 && running(); i++) SystemClock.sleep(100);
            if (running()) call(vm, "stop");
            vm = null;
            log("off");
        } finally {
            synchronized (machine) {
                stopping = false;
                machine.notifyAll();
            }
        }
    }

    // ---- talking to it ----

    private static ParcelFileDescriptor dial(Object target) throws Exception {
        return (ParcelFileDescriptor) call(target, "connectVsock", (long) AGENT_PORT);
    }

    private static void send(OutputStream out, JSONObject req) throws IOException {
        out.write((req + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static JSONObject answer(InputStream in) throws Exception {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) throw new IOException("Linux hung up");
            line.write(c);
        }
        JSONObject o = new JSONObject(line.toString("UTF-8"));
        if (!o.getBoolean("ok")) throw new IOException(o.getString("error"));
        return o;
    }

    private JSONObject ask(JSONObject req) throws Exception {
        Object target = vm;
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        AtomicReference<ParcelFileDescriptor> socket = new AtomicReference<>();
        Future<JSONObject> reply = controls.submit(() -> {
            try (ParcelFileDescriptor fd = dial(target)) {
                socket.set(fd);
                if (Thread.currentThread().isInterrupted() || SystemClock.elapsedRealtime() >= deadline) {
                    throw new IOException("Linux timed out on " + req.optString("op"));
                }
                send(new FileOutputStream(fd.getFileDescriptor()), req);
                return answer(new java.io.FileInputStream(fd.getFileDescriptor()));
            }
        });
        try {
            return reply.get(deadline - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } catch (TimeoutException e) {
            throw new IOException("Linux timed out on " + req.optString("op"), e);
        } finally {
            // Interrupt alone won't unblock a vsock read or write.
            if (reply.cancel(true) && socket.get() != null) shutdown(socket.get(), OsConstants.SHUT_RDWR);
        }
    }

    private interface Work<T> { T go() throws Exception; }

    private void reserve() throws Exception {
        synchronized (machine) {
            up();
            busy++;
        }
    }

    /** Keeps the machine up while [w] runs. */
    private <T> T using(Work<T> w) throws Exception {
        reserve();
        try {
            return w.go();
        } finally {
            done();
        }
    }

    private void done() {
        synchronized (machine) {
            busy--;
            idleSince = SystemClock.elapsedRealtime();
        }
    }

    /** Whether the tools are in. The first start puts them there, which needs the network and some minutes. */
    private boolean provisioned() {
        File done = new File(HOME, "tools-in");
        if (done.exists()) return true;
        try {
            return running() && ask(new JSONObject().put("op", "status")).optBoolean("ready") && done.createNewFile();
        } catch (Exception e) {
            return false;
        }
    }

    // ---- what Layer asks for ----

    @Override public int state() {
        long me = enter();
        try {
            if (!installed()) return NOT_INSTALLED;
            return provisioned() ? READY : SETTING_UP;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public String status() {
        long me = enter();
        try {
            return describe().toString();
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    private JSONObject describe() {
        JSONObject o = new JSONObject();
        boolean on = running();
        try {
            if (on) o = ask(new JSONObject().put("op", "status"));
        } catch (Exception e) {
            note = e.getMessage();
        }
        try {
            o.put("installed", installed()).put("running", on).put("commands", busy);
        } catch (Exception e) {
            note = e.getMessage();
        }
        return o;
    }

    @Override public ParcelFileDescriptor run(String folder, String run, String script, int seconds) {
        long me = enter();
        try {
            return start(folder, run, script, seconds);
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    /** Returns at once; starting the machine, if need be, counts as the script's first silence. */
    private ParcelFileDescriptor start(String folder, String run, String script, int seconds) {
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (IOException e) {
            throw new IllegalStateException(e.toString());
        }
        new Thread(() -> {
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                try {
                    using(() -> {
                        if (!provisioned()) throw new IOException("Linux is still being set up; this takes some minutes the first time");
                        try (ParcelFileDescriptor fd = dial(vm)) {
                            send(new FileOutputStream(fd.getFileDescriptor()),
                                    new JSONObject().put("op", "run").put("folder", folder).put("run", run).put("command", script).put("seconds", seconds));
                            InputStream in = new java.io.FileInputStream(fd.getFileDescriptor());
                            byte[] b = new byte[65536];
                            boolean ended = false;
                            for (int n; (n = in.read(b)) > 0; ) {
                                out.write(b, 0, n);
                                for (int i = 0; i < n && !ended; i++) ended = b[i] == 0x1e;
                            }
                            if (!ended) throw new IOException("Linux stopped in the middle of this");
                        }
                        return null;
                    });
                } catch (Exception e) {
                    out.write(("error: " + e.getMessage() + "\u001e1").getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                stopRun(run); // nobody's listening any more
            }
        }, "run").start();
        return pipe[0];
    }

    // A reservation spans both RPCs. Never put a six-hour wait on a Binder
    // thread or the short-lived control pool. Only terminal results need disk.
    private final java.util.Map<String, String> activeTasks = new java.util.HashMap<>();
    private final java.util.Set<String> cancelledTasks = new java.util.HashSet<>();
    private final android.util.AtomicFile journal = new android.util.AtomicFile(new File(HOME, "tasks.json"));

    private JSONObject outcomes() throws Exception {
        if (!journal.getBaseFile().exists()) return new JSONObject();
        return new JSONObject(new String(journal.readFully(), StandardCharsets.UTF_8));
    }

    private void save(JSONObject rows) throws IOException {
        FileOutputStream out = journal.startWrite();
        try {
            out.write(rows.toString().getBytes(StandardCharsets.UTF_8));
            journal.finishWrite(out);
        } catch (IOException e) {
            journal.failWrite(out);
            throw e;
        }
    }

    @Override public String startTask(String folder, String taskId, String script, int seconds) {
        long me = enter();
        try {
            synchronized (activeTasks) {
                if (!taskId.matches("t-[a-zA-Z0-9_-]{1,98}") || !folder.matches("[a-zA-Z0-9_-]{1,100}") ||
                        seconds < 1 || seconds > 21600) throw new IllegalArgumentException("Invalid task");
                JSONObject rows = outcomes();
                if (rows.has(taskId) || activeTasks.containsKey(taskId) || activeTasks.size() >= 8 ||
                        java.util.Collections.frequency(activeTasks.values(), folder) >= 3 ||
                        rows.length() + activeTasks.size() >= 32) throw new IOException("Task limit reached");
                reserve();
                try {
                    if (!provisioned()) throw new IOException("Linux is still being set up");
                    long started = System.currentTimeMillis();
                    JSONObject reply = ask(new JSONObject().put("op", "start").put("taskId", taskId)
                            .put("folder", folder).put("command", script).put("seconds", seconds));
                    activeTasks.put(taskId, folder);
                    Object target = vm;
                    new Thread(() -> waitTask(target, taskId), "task-" + taskId).start();
                    return reply.put("started", started).toString();
                } catch (Exception e) {
                    activeTasks.remove(taskId);
                    stopRun(taskId);
                    done();
                    throw e;
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    private void waitTask(Object target, String id) {
        JSONObject result;
        try (ParcelFileDescriptor fd = dial(target)) {
            send(new FileOutputStream(fd.getFileDescriptor()), new JSONObject().put("op", "wait").put("taskId", id));
            result = answer(new java.io.BufferedInputStream(new java.io.FileInputStream(fd.getFileDescriptor())));
        } catch (Exception e) {
            log("task wait: " + e);
            stopRun(id);
            result = new JSONObject(java.util.Collections.singletonMap("state", "interrupted"));
        }
        try {
            synchronized (activeTasks) {
                activeTasks.remove(id);
                if (cancelledTasks.remove(id)) result.put("state", "stopped");
                save(outcomes().put(id, result));
            }
        } catch (Exception e) {
            log("task journal: " + e);
        } finally {
            done();
        }
        try { notifyLayer("tasks"); } catch (Exception e) { log("task hint: " + e); }
    }

    @Override public String listTasks() {
        long me = enter();
        try {
            synchronized (activeTasks) {
                JSONObject rows = outcomes();
                for (String id : activeTasks.keySet()) rows.put(id, new JSONObject().put("state", "running"));
                return rows.toString();
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public void stopTask(String id) {
        long me = enter();
        try {
            synchronized (activeTasks) {
                if (activeTasks.containsKey(id)) {
                    ask(new JSONObject().put("op", "stop").put("run", id));
                    cancelledTasks.add(id);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public void ackTask(String id) {
        long me = enter();
        try {
            synchronized (activeTasks) {
                JSONObject rows = outcomes();
                if (rows.remove(id) != null) save(rows);
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public void stop(String run) {
        long me = enter();
        try {
            stopRun(run);
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    private void stopRun(String run) {
        try {
            if (running()) ask(new JSONObject().put("op", "stop").put("run", run));
        } catch (Exception e) {
            log("stop: " + e);
        }
    }

    @Override public String put(String path, ParcelFileDescriptor data, long size) {
        long me = enter();
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(data)) {
            return using(() -> {
                try (ParcelFileDescriptor fd = dial(vm)) {
                    OutputStream out = new FileOutputStream(fd.getFileDescriptor());
                    send(out, new JSONObject().put("op", "put").put("path", path).put("size", size));
                    in.transferTo(out);
                    answer(new java.io.FileInputStream(fd.getFileDescriptor()));
                }
                return "";
            });
        } catch (Exception e) {
            return String.valueOf(e.getMessage());
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public ParcelFileDescriptor get(String path) {
        long me = enter();
        boolean reserved = false;
        ParcelFileDescriptor fd = null;
        try {
            reserve();
            reserved = true;
            fd = dial(vm);
            InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd);
            send(new FileOutputStream(fd.getFileDescriptor()), new JSONObject().put("op", "get").put("path", path));
            answer(in);
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            new Thread(() -> {
                try (in; OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    in.transferTo(out);
                } catch (IOException ignored) {
                } finally {
                    done();
                }
            }, "get").start();
            return pipe[0];
        } catch (Exception e) {
            closeStream(fd);
            if (reserved) done();
            return null;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public ParcelFileDescriptor connect(int port) {
        if (port < 1 || port > 65535) return null;
        long me = enter();
        ParcelFileDescriptor fd = null;
        ParcelFileDescriptor[] pair = null;
        boolean reserved = false;
        try {
            reserve();
            reserved = true;
            fd = dial(vm);
            send(new FileOutputStream(fd.getFileDescriptor()), new JSONObject().put("op", "connect").put("port", port));
            answer(new java.io.FileInputStream(fd.getFileDescriptor()));
            pair = ParcelFileDescriptor.createSocketPair();
            AtomicInteger remaining = new AtomicInteger(2);
            pump(pair[1], fd, remaining);
            pump(fd, pair[1], remaining);
            return pair[0];
        } catch (Exception e) {
            closeStream(fd);
            if (pair != null) {
                closeStream(pair[0]);
                closeStream(pair[1]);
            }
            if (reserved) done();
            return null;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    private static void closeStream(ParcelFileDescriptor fd) {
        if (fd != null) try { fd.close(); } catch (IOException ignored) {}
    }

    private static void shutdown(ParcelFileDescriptor fd, int how) {
        try { Os.shutdown(fd.getFileDescriptor(), how); } catch (Exception ignored) {}
    }

    private void pump(ParcelFileDescriptor src, ParcelFileDescriptor dst, AtomicInteger remaining) {
        Thread t = new Thread(() -> {
            try {
                InputStream in = new java.io.FileInputStream(src.getFileDescriptor());
                OutputStream out = new FileOutputStream(dst.getFileDescriptor());
                byte[] buffer = new byte[65536];
                for (int n; (n = in.read(buffer)) >= 0; ) out.write(buffer, 0, n);
                // A full close (including owner Stop) must wake the other pump
                // even if the server never sends another event.
                android.system.StructPollfd poll = new android.system.StructPollfd();
                poll.fd = src.getFileDescriptor();
                Os.poll(new android.system.StructPollfd[]{poll}, 0);
                shutdown(dst, (poll.revents & OsConstants.POLLHUP) != 0 ? OsConstants.SHUT_RDWR : OsConstants.SHUT_WR);
            } catch (Exception e) {
                shutdown(src, OsConstants.SHUT_RDWR);
                shutdown(dst, OsConstants.SHUT_RDWR);
            } finally {
                if (remaining.decrementAndGet() == 0) {
                    closeStream(src);
                    closeStream(dst);
                    done();
                }
            }
        }, "linux-connect");
        t.setDaemon(true);
        t.start();
    }

    @Override public String reset() {
        long me = enter();
        try {
            return using(() -> {
                notifyLayer("reset");
                ask(new JSONObject().put("op", "reset"));
                return "";
            });
        } catch (Exception e) {
            return String.valueOf(e.getMessage());
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    // ---- as a command, for the shell user ----

    private void serve(LocalServerSocket door) {
        while (true) {
            try {
                LocalSocket s = door.accept();
                Credentials who = s.getPeerCredentials();
                if (who.getUid() != android.os.Process.myUid()) { s.close(); continue; }
                new Thread(() -> {
                    try (s) {
                        JSONObject req = new JSONObject(new DataInputStream(s.getInputStream()).readUTF());
                        OutputStream out = s.getOutputStream();
                        try {
                            switch (req.getString("op")) {
                                case "introduce" -> { introduce(); out.write("running\n\u001e0".getBytes(StandardCharsets.UTF_8)); }
                                case "status" -> out.write((describe().toString(1) + "\n\u001e0").getBytes(StandardCharsets.UTF_8));
                                case "off" -> { off(); out.write("off\n\u001e0".getBytes(StandardCharsets.UTF_8)); }
                                case "quit" -> { off(); out.write("bye\n\u001e0".getBytes(StandardCharsets.UTF_8)); out.flush(); System.exit(0); }
                                case "run" -> {
                                    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(
                                            start(req.getString("folder"), "cli" + SystemClock.elapsedRealtimeNanos(), req.getString("command"), req.optInt("seconds", 600)))) {
                                        in.transferTo(out);
                                    }
                                }
                                case "reset" -> {
                                    String r = reset();
                                    out.write((r.isEmpty() ? "done\n\u001e0" : "error: " + r + "\n\u001e1").getBytes(StandardCharsets.UTF_8));
                                }
                                default -> throw new IOException("run <folder> <script> | status | reset | off | quit");
                            }
                        } catch (Exception e) {
                            out.write(("error: " + e.getMessage() + "\n\u001e1").getBytes(StandardCharsets.UTF_8));
                        }
                        out.flush();
                        // The machine's manager is our child and has a copy of this if it started meanwhile, so closing isn't enough.
                        s.shutdownOutput();
                    } catch (Exception e) {
                        log("command: " + e);
                    }
                }, "command").start();
            } catch (IOException e) {
                log("door: " + e);
                SystemClock.sleep(1_000);
            }
        }
    }

    /** run &lt;folder&gt; &lt;script&gt; | status | reset | off | quit */
    private static int command(String[] a) throws Exception {
        JSONObject req = new JSONObject().put("op", a[0]);
        if (a.length > 1) req.put("folder", a[1]);
        if (a.length > 2) req.put("command", String.join(" ", java.util.Arrays.copyOfRange(a, 2, a.length)));
        try (LocalSocket s = new LocalSocket()) {
            s.connect(new LocalSocketAddress(SOCKET));
            new java.io.DataOutputStream(s.getOutputStream()).writeUTF(req.toString());
            InputStream in = s.getInputStream();
            byte[] b = new byte[65536];
            StringBuilder code = null;
            for (int n; (n = in.read(b)) > 0; ) {
                int end = 0;
                while (code == null && end < n && b[end] != 0x1e) end++;
                if (code == null) System.out.write(b, 0, end);
                if (code == null && end < n) { code = new StringBuilder(); end++; }
                if (code != null) code.append(new String(b, end, n - end, StandardCharsets.UTF_8));
                System.out.flush();
            }
            if (code == null) return 1;
            if (code.toString().equals("late")) { System.out.println("(out of time)"); return 124; }
            return Integer.parseInt(code.toString().trim());
        } catch (IOException e) {
            System.out.println("Linux's server isn't running. Open Helm or Layer to start it.");
            return 1;
        }
    }
}
