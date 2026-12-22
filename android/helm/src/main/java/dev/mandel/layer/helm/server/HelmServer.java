package dev.mandel.layer.helm.server;

import android.annotation.SuppressLint;
import android.app.UiAutomation;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs as the shell user (uid 2000), from Helm's own APK:
 *
 *   CLASSPATH=<base.apk> app_process /system/bin dev.mandel.layer.helm.server.HelmServer
 *
 * It makes hidden displays, opens apps on them, reads them as text, taps and
 * types, and runs commands. It hands its binder to Helm through Helm's
 * provider and to nobody else; Helm pokes {@link #PORT} when it needs it again
 * (after its process restarts). When Helm dies, every hidden screen closes and
 * its apps go back to the owner.
 */
@SuppressLint({"PrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi"})
public final class HelmServer extends IHelmServer.Stub {
    public static final int VERSION = 13;
    public static final int PORT = 28417;
    static final String PKG = "dev.mandel.layer.helm";
    static final String AUTHORITY = PKG + ".server";

    // DisplayManager flags: public, presentation, own content only, touch, rotates with content,
    // trusted, own display group, always unlocked, own focus. Without "destroy content on
    // removal", apps move to the back of the main display when the screen closes.
    // The last keeps it from ever taking the focus, and with it the keyboard, from the owner's screen.
    private static final int FLAGS = 1 | 2 | 8 | 1 << 6 | 1 << 7 | 1 << 10 | 1 << 11 | 1 << 12 | 1 << 14 | 1 << 16;
    private static final int FLAGS_BASIC = 1 | 2 | 8 | 1 << 6 | 1 << 7 | 1 << 10;

    private static final int IME_HIDE = 2;

    private final Context ctx;
    private final DisplayManager displays;
    private final Handler frames;
    private final SparseArray<Screen> screens = new SparseArray<>();
    private final SparseArray<VirtualDisplay> mirrors = new SparseArray<>();
    private int nextMirror = 1;
    private int helmUid = -1;
    private IHelmListener listener;
    private UiAutomation ui;

    private final Object input;
    private final Method inject;
    private final Method setDisplayId;
    private final Object tasks; // IActivityTaskManager
    private final Object windows; // IWindowManager
    private final Object power; // IPowerManager

    /** One hidden display, its latest frame, and the controls the model last saw. */
    private static final class Screen {
        int id, width, height;
        VirtualDisplay display;
        ImageReader reader;
        Image last;
        long lastFrameAt;
        List<AccessibilityNodeInfo> items = new ArrayList<>();
        String[] seen = {};
        int[] seenAt = {};
        final List<Integer> taskIds = new ArrayList<>();
        /** Elements scripts were given, by ref. Refs aren't reused, so an old one can't mean something else. */
        private final java.util.LinkedHashMap<Integer, AccessibilityNodeInfo> kept = new java.util.LinkedHashMap<>();
        private int refs;

        synchronized int keep(AccessibilityNodeInfo n) {
            kept.put(++refs, n);
            if (kept.size() > 8_000) kept.remove(kept.keySet().iterator().next());
            return refs;
        }

        synchronized AccessibilityNodeInfo kept(int ref) { return kept.get(ref); }
    }

    private HelmServer(Context ctx) throws Exception {
        this.ctx = ctx;
        Constructor<DisplayManager> c = DisplayManager.class.getDeclaredConstructor(Context.class);
        c.setAccessible(true);
        displays = c.newInstance(ctx);
        HandlerThread t = new HandlerThread("frames");
        t.start();
        frames = new Handler(t.getLooper());
        Class<?> im = Class.forName("android.hardware.input.InputManagerGlobal");
        input = im.getMethod("getInstance").invoke(null);
        inject = im.getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplayId = InputEvent.class.getMethod("setDisplayId", int.class);
        tasks = service("activity_task", "android.app.IActivityTaskManager");
        windows = service("window", "android.view.IWindowManager");
        power = service("power", "android.os.IPowerManager");
    }

    private static Object service(String name, String type) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        return Class.forName(type + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Context system = (Context) at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null));
        Context shell = new ContextWrapper(system) {
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public Context getApplicationContext() { return this; }
            @Override public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build();
            }
        };
        ServerSocket poke;
        try {
            poke = new ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"));
        } catch (java.io.IOException e) {
            // One is running already; have it introduce itself again.
            new Socket("127.0.0.1", PORT).close();
            System.out.println("already running");
            System.exit(0);
            return;
        }
        guard();
        reader(false); // left on, if the last one was killed
        HelmServer server = new HelmServer(shell);
        server.introduce();
        Thread t = new Thread(() -> {
            while (true) {
                try (Socket s = poke.accept()) {
                    server.introduce();
                } catch (Exception e) {
                    System.err.println("introduce: " + e);
                }
            }
        }, "poke");
        t.start();
        Thread watch = new Thread(server::watchOwner, "watch");
        watch.setDaemon(true);
        watch.start();
        System.out.println("helm server " + VERSION + " ready");
        Looper.loop();
    }

    /** Gives Helm our binder by calling its provider, as `content call` would. */
    private void introduce() throws Exception {
        helmUid = system().getPackageManager().getPackageUid(PKG, 0);
        Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        IBinder token = new Binder();
        Object holder = am.getClass().getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(am, AUTHORITY, 0, token, "helm");
        if (holder == null) throw new IllegalStateException("Helm isn't installed");
        try {
            Object info = holder.getClass().getField("info").get(holder);
            String pkg = ((android.content.pm.ProviderInfo) info).packageName;
            if (!PKG.equals(pkg)) throw new SecurityException("provider belongs to " + pkg);
            Object provider = holder.getClass().getField("provider").get(holder);
            Bundle b = new Bundle();
            b.putBinder("server", this);
            provider.getClass().getMethod("call", AttributionSource.class, String.class, String.class, String.class, Bundle.class)
                    .invoke(provider, ctx.getAttributionSource(), AUTHORITY, "server", null, b);
        } finally {
            am.getClass().getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class).invoke(am, AUTHORITY, token, 0);
        }
    }

    private Context system() { return ((ContextWrapper) ctx).getBaseContext(); }

    private void checkCaller() {
        int uid = Binder.getCallingUid();
        if (uid != helmUid && uid != android.os.Process.myUid()) throw new SecurityException("only Helm may call");
    }

    private Screen screen(int id) {
        checkCaller();
        synchronized (screens) {
            Screen s = screens.get(id);
            if (s == null) throw new IllegalArgumentException("no such screen");
            return s;
        }
    }

    // ---- screens ----

    @Override public int version() { return VERSION; }

    @Override public void setListener(IHelmListener l) {
        checkCaller();
        listener = l;
        try {
            l.asBinder().linkToDeath(() -> { if (listener == l) { listener = null; releaseAll(); } }, 0);
        } catch (Exception e) {
            releaseAll();
        }
    }

    @Override public int createScreen(int width, int height, int dpi) {
        checkCaller();
        long me = Binder.clearCallingIdentity();
        try {
            Screen s = new Screen();
            s.width = width;
            s.height = height;
            s.reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
            s.reader.setOnImageAvailableListener(r -> {
                synchronized (s) {
                    Image i;
                    try { i = r.acquireLatestImage(); } catch (IllegalStateException e) { return; }
                    if (i == null) return;
                    if (s.last != null) s.last.close();
                    s.last = i;
                    s.lastFrameAt = SystemClock.uptimeMillis();
                }
            }, frames);
            try {
                s.display = displays.createVirtualDisplay("helm", width, height, dpi, s.reader.getSurface(), FLAGS);
            } catch (SecurityException e) {
                s.display = displays.createVirtualDisplay("helm", width, height, dpi, s.reader.getSurface(), FLAGS_BASIC);
            }
            s.id = s.display.getDisplay().getDisplayId();
            synchronized (screens) {
                if (screens.size() == 0) reader(true);
                screens.put(s.id, s);
            }
            imePolicy(s.id, IME_HIDE);
            return s.id;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public void releaseScreen(int id) {
        checkCaller();
        Screen s;
        synchronized (screens) {
            s = screens.get(id);
            screens.remove(id);
        }
        if (s != null) close(s);
    }

    private void close(Screen s) {
        long me = Binder.clearCallingIdentity();
        try {
            s.display.release();
            synchronized (s) {
                if (s.last != null) s.last.close();
                s.last = null;
                s.reader.close();
            }
            synchronized (screens) { if (screens.size() == 0) reader(false); }
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    private void releaseAll() {
        List<Screen> all = new ArrayList<>();
        synchronized (screens) {
            for (int i = 0; i < screens.size(); i++) all.add(screens.valueAt(i));
            screens.clear();
        }
        synchronized (mirrors) {
            for (int i = 0; i < mirrors.size(); i++) mirrors.valueAt(i).release();
            mirrors.clear();
        }
        for (Screen s : all) close(s);
    }

    @Override public int mirror(int id, Surface surface, int width, int height) {
        screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            VirtualDisplay v = (VirtualDisplay) DisplayManager.class
                    .getMethod("createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class)
                    .invoke(null, "helm-view", width, height, id, surface);
            synchronized (mirrors) {
                mirrors.put(nextMirror, v);
                return nextMirror++;
            }
        } catch (Exception e) {
            throw new IllegalStateException("mirror: " + e);
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public void unmirror(int token) {
        checkCaller();
        synchronized (mirrors) {
            VirtualDisplay v = mirrors.get(token);
            mirrors.remove(token);
            if (v != null) v.release();
        }
    }

    // ---- apps ----

    @Override public String open(int id, String[] intent, String pkg) {
        Screen s = screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            s.seen = new String[0];
            for (String x : intent) if (x.startsWith("--display") || x.equals("--user")) return "error: " + x + " isn't allowed";
            if (PKG.equals(pkg)) return "error: that's Helm itself";
            if (pkg != null && pkg.equals(ownerApp())) return "error: the owner is using that app right now; do something else or ask";
            List<String> cmd = new ArrayList<>(List.of("am", "start", "-W", "--display", "" + id));
            cmd.addAll(List.of(intent));
            String out = exec(cmd, null, 15_000);
            if (out.contains("Error") || out.contains("Exception")) return "error: " + clip(out, 400);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^Activity: ([\\w.]+)/").matcher(out);
            String arrived = arrived(s, m.find() ? m.group(1) : pkg);
            if (arrived != null) {
                System.err.println("open " + String.join(" ", intent) + ": " + arrived + "\n" + out);
                return "error: it was started, but didn't come up on your screen; try again";
            }
            drawn(s);
            settle(s, 1000); // whoever reads it next waits for the rest
            trackTasks(s);
            return "opened";
        } catch (Exception e) {
            return "error: " + e;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public boolean takeBack(int id, String pkg) {
        Screen s = screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            for (Object t : rootTasks(0)) {
                android.content.ComponentName base = (android.content.ComponentName) field(t, "baseActivity");
                if (base == null || !pkg.equals(base.getPackageName()) || (Boolean) field(t, "visible")) continue;
                int task = (Integer) field(t, "taskId");
                tasks.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class).invoke(tasks, task, id);
                synchronized (s.taskIds) { s.taskIds.add(task); }
                drawn(s);
                SystemClock.sleep(1000); // its first picture is blank
                settle(s, 3000);
                return true;
            }
        } catch (Exception e) {
            System.err.println("take back: " + e);
        } finally {
            Binder.restoreCallingIdentity(me);
        }
        return false;
    }

    // ---- making Chrome readable ----

    private static final String READER = PKG + "/" + PKG + ".Reader";

    /** Adds our accessibility service to the owner's own, or takes only ours away. */
    private static void reader(boolean on) {
        try {
            String had = exec(List.of("settings", "get", "secure", "enabled_accessibility_services"), null, 5000);
            List<String> all = new ArrayList<>();
            for (String x : had.split(":")) if (x.contains("/") && !x.equals(READER)) all.add(x);
            boolean others = !all.isEmpty();
            if (on) all.add(READER);
            if (on == had.contains(READER)) return;
            if (all.isEmpty()) exec(List.of("settings", "delete", "secure", "enabled_accessibility_services"), null, 5000);
            else exec(List.of("settings", "put", "secure", "enabled_accessibility_services", String.join(":", all)), null, 5000);
            if (on || !others) exec(List.of("settings", "put", "secure", "accessibility_enabled", on ? "1" : "0"), null, 5000);
        } catch (Exception e) {
            System.err.println("reader: " + e);
        }
    }

    /** Waits for something to be drawn on a screen that's just been given an app. */
    /**
     * Makes sure an app just started is on this screen. One that was open before
     * can stay on the display it was on; then it's brought over, unless the
     * owner is looking at it. Null once it's here, or why not.
     */
    private String arrived(Screen s, String pkg) throws Exception {
        for (int i = 0; i < 25; i++) {
            for (Object t : rootTasks(s.id)) {
                android.content.ComponentName top = (android.content.ComponentName) field(t, "topActivity");
                if (top != null && (pkg == null || pkg.equals(top.getPackageName()) || (Boolean) field(t, "visible"))) return null;
            }
            if (i == 5 || i == 15) for (Object t : rootTasks(0)) {
                android.content.ComponentName base = (android.content.ComponentName) field(t, "baseActivity");
                if (pkg == null || base == null || !pkg.equals(base.getPackageName()) || (Boolean) field(t, "visible")) continue;
                System.err.println("bringing over " + pkg);
                tasks.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class).invoke(tasks, (Integer) field(t, "taskId"), s.id);
                break;
            }
            SystemClock.sleep(200);
        }
        return pkg + " isn't on display " + s.id;
    }

    private static void drawn(Screen s) {
        for (int i = 0; i < 40; i++) {
            synchronized (s) { if (s.last != null) return; }
            SystemClock.sleep(100);
        }
    }

    private List<?> rootTasks(int display) throws Exception {
        return (List<?>) tasks.getClass().getMethod("getAllRootTaskInfosOnDisplay", int.class).invoke(tasks, display);
    }

    private static Object field(Object o, String name) throws Exception { return o.getClass().getField(name).get(o); }

    private void trackTasks(Screen s) throws Exception {
        for (Object t : rootTasks(s.id)) {
            int task = (Integer) field(t, "taskId");
            synchronized (s.taskIds) { if (!s.taskIds.contains(task)) s.taskIds.add(task); }
        }
    }

    /** Package in front on the owner's own screen, looking past Helm's sheet, or null. */
    private String ownerApp() throws Exception {
        for (Object t : rootTasks(0)) {
            if (!(Boolean) field(t, "visible")) continue;
            android.content.ComponentName top = (android.content.ComponentName) field(t, "topActivity");
            if (top != null && !PKG.equals(top.getPackageName())) return top.getPackageName();
        }
        return null;
    }

    /**
     * If the owner opens an app Helm is using, Android moves its one window to
     * the main display. Take it back and show it inside Helm instead.
     */
    private void watchOwner() {
        while (true) {
            SystemClock.sleep(400);
            List<Screen> all = new ArrayList<>();
            synchronized (screens) { for (int i = 0; i < screens.size(); i++) all.add(screens.valueAt(i)); }
            if (all.isEmpty()) continue;
            if (SystemClock.uptimeMillis() - keptAwakeAt > 4_000) {
                keptAwakeAt = SystemClock.uptimeMillis();
                for (Screen s : all) keepAwake(s.id);
            }
            try {
                for (Screen s : all) trackTasks(s);
                for (Object t : rootTasks(0)) {
                    if (!(Boolean) field(t, "visible")) continue;
                    int task = (Integer) field(t, "taskId");
                    for (Screen s : all) {
                        boolean ours;
                        synchronized (s.taskIds) { ours = s.taskIds.contains(task); }
                        if (!ours) continue;
                        tasks.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class).invoke(tasks, task, s.id);
                        exec(List.of("am", "start", "-n", PKG + "/.MainActivity", "--ei", "screen", "" + s.id), null, 5000);
                        IHelmListener l = listener;
                        if (l != null) l.onOpenedByOwner(s.id);
                    }
                }
            } catch (Exception e) {
                System.err.println("watch: " + e);
            }
        }
    }

    private long keptAwakeAt;

    /**
     * Hidden screens sleep on the phone's own timeout, and an app on a
     * sleeping screen stops. Counting as use keeps just that screen on; the
     * owner's screen can be off and locked meanwhile.
     */
    private void keepAwake(int id) {
        try {
            power.getClass().getMethod("userActivity", int.class, long.class, int.class, int.class).invoke(power, id, SystemClock.uptimeMillis(), 0, 0);
            android.view.Display d = displays.getDisplay(id);
            if (d != null && d.getState() == android.view.Display.STATE_OFF) {
                exec(List.of("input", "-d", "" + id, "keyevent", "KEYCODE_WAKEUP"), null, 5000);
            }
        } catch (Exception e) {
            System.err.println("keep awake: " + e);
        }
    }

    // ---- reading ----

    private synchronized UiAutomation ui() throws Exception {
        if (ui != null) return ui;
        HandlerThread t = new HandlerThread("ui");
        t.start();
        Object conn = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance();
        Constructor<?> k = UiAutomation.class.getDeclaredConstructor(Looper.class, Class.forName("android.app.IUiAutomationConnection"));
        k.setAccessible(true);
        UiAutomation u = (UiAutomation) k.newInstance(t.getLooper(), conn);
        Method m = UiAutomation.class.getDeclaredMethod("connect", int.class);
        m.setAccessible(true);
        m.invoke(u, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        android.accessibilityservice.AccessibilityServiceInfo i = u.getServiceInfo();
        i.flags |= android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                // Without this, the words beside a web page's boxes and in many apps' rows are left out.
                | android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        u.setServiceInfo(i);
        SystemClock.sleep(500);
        // Toasts are gone before the screen is next read.
        u.setOnAccessibilityEventListener(e -> {
            if (e.getEventType() != android.view.accessibility.AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED || !String.valueOf(e.getClassName()).contains("Toast")) return;
            String text = String.join(" ", e.getText().stream().map(String::valueOf).toList());
            synchronized (toasts) { toasts.add(new String[] {String.valueOf(e.getPackageName()), text}); if (toasts.size() > 50) toasts.remove(0); }
        });
        ui = u;
        return u;
    }

    private final List<String[]> toasts = new ArrayList<>();

    @Override public String messages(int id) {
        screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            List<String> here = new ArrayList<>();
            for (Object t : rootTasks(id)) {
                android.content.ComponentName c = (android.content.ComponentName) field(t, "topActivity");
                if (c != null) here.add(c.getPackageName());
            }
            StringBuilder out = new StringBuilder();
            synchronized (toasts) {
                for (String[] t : toasts) if (here.contains(t[0])) out.append(t[1].replace('\n', ' ')).append('\n');
                toasts.removeIf(t -> here.contains(t[0]));
            }
            return out.toString();
        } catch (Exception e) {
            return "";
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public String reread(int id) {
        Screen s = screen(id);
        return act(() -> {
            List<AccessibilityNodeInfo> items = new ArrayList<>();
            String text = read(id, items);
            s.items = items;
            return text.isEmpty() ? "(nothing readable; use look)" : text;
        });
    }

    @Override public String see(int id) {
        Screen s = screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            // Something always moves in some apps, so it's the words that have to be still.
            settle(s, 500);
            List<AccessibilityNodeInfo> items = new ArrayList<>();
            String text = "";
            // Loaded means: it says something, and has stopped changing. Up to a limit, since some things never stop.
            long start = SystemClock.uptimeMillis(), changed = start;
            while (true) {
                List<AccessibilityNodeInfo> found = new ArrayList<>();
                String now = read(id, found);
                long at = SystemClock.uptimeMillis();
                if (!now.equals(text) || now.isEmpty()) changed = at;
                text = now;
                items = found;
                if (at - changed >= STILL_MS || at - start >= LOAD_MS) break;
                SystemClock.sleep(200);
            }
            s.items = items;
            return text.isEmpty() ? "(nothing readable; use look)" : text;
        } catch (Exception e) {
            return "error: " + e;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public String seeOwner() {
        checkCaller();
        long me = Binder.clearCallingIdentity();
        try {
            String app = ownerApp();
            return (app == null ? "" : "App: " + app + "\n") + read(0, new ArrayList<>());
        } catch (Exception e) {
            return "error: " + e;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public ParcelFileDescriptor nodes(int id) {
        Screen s = screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            StringBuilder out = new StringBuilder("[");
            List<AccessibilityNodeInfo> roots = new ArrayList<>();
            List<AccessibilityWindowInfo> ws = ui().getWindowsOnAllDisplays().get(id);
            if (ws != null) for (AccessibilityWindowInfo w : ws) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root != null) roots.add(root);
            }
            java.util.Map<AccessibilityNodeInfo, List<Integer>> drawn = drawn(s, roots);
            for (AccessibilityNodeInfo root : roots) raw(s, root, 0, out, drawn);
            lines(s, 0, drawn.get(null), out);
            if (out.length() > 1) out.setLength(out.length() - 2);
            byte[] all = out.append(']').toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            new Thread(() -> {
                try (java.io.OutputStream o = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) { o.write(all); } catch (java.io.IOException e) { /* nobody's reading */ }
            }).start();
            return pipe[0];
        } catch (Exception e) {
            throw new IllegalStateException(e.toString());
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    /** One element and those in it, as JSON with only what isn't usual. */
    private void raw(Screen s, AccessibilityNodeInfo n, int parent, StringBuilder out, java.util.Map<AccessibilityNodeInfo, List<Integer>> drawn) {
        int ref = describe(s, n, parent, out, drawn);
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) raw(s, c, ref, out, drawn);
        }
        lines(s, ref, drawn.get(n), out);
    }

    /** Lines that are only drawn, as elements that can be tapped where they are. */
    private static void lines(Screen s, int parent, List<Integer> which, StringBuilder out) {
        if (which != null) for (int i : which) {
            out.append("{\"ref\":0,\"in\":").append(parent).append(",\"class\":\"Drawn\",\"at\":[").append(s.seenAt[i * 4]).append(',').append(s.seenAt[i * 4 + 1]).append(',').append(s.seenAt[i * 4 + 2]).append(',').append(s.seenAt[i * 4 + 3]).append(']');
            put(out, "text", s.seen[i]);
            out.append("},\n");
        }
    }

    private int describe(Screen s, AccessibilityNodeInfo n, int parent, StringBuilder out, java.util.Map<AccessibilityNodeInfo, List<Integer>> drawn) {
        int ref = s.keep(n);
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        out.append("{\"ref\":").append(ref).append(",\"in\":").append(parent)
                .append(",\"at\":[").append(b.left).append(',').append(b.top).append(',').append(b.right).append(',').append(b.bottom).append(']');
        put(out, "class", String.valueOf(n.getClassName()).replaceAll(".*[.]", ""));
        put(out, "text", n.getText());
        put(out, "desc", n.getContentDescription());
        put(out, "hint", n.getHintText());
        put(out, "state", n.getStateDescription());
        if (android.os.Build.VERSION.SDK_INT >= 36) put(out, "more", n.getSupplementalDescription());
        put(out, "role", n.getExtras().getCharSequence("AccessibilityNodeInfo.roleDescription"));
        put(out, "id", n.getViewIdResourceName() == null ? null : n.getViewIdResourceName().replaceAll(".*/", ""));
        if (parent == 0) put(out, "app", n.getPackageName());
        if (n.isClickable() || n.isEditable() || n.isCheckable() || n.isScrollable()) put(out, "name", name(s, n, drawn));
        flag(out, "can", n.isClickable());
        flag(out, "edit", n.isEditable());
        flag(out, "scrolls", n.isScrollable());
        flag(out, "sideways", n.isScrollable() && sideways(n));
        if (n.isCheckable()) out.append(",\"checked\":").append(n.isChecked());
        flag(out, "selected", n.isSelected());
        flag(out, "focused", n.isFocused());
        flag(out, "off", !n.isEnabled());
        flag(out, "hidden", !n.isVisibleToUser());
        if (place(n) != 0) out.append(",\"place\":").append(place(n));
        out.append("},\n");
        return ref;
    }

    private static void put(StringBuilder out, String name, CharSequence v) {
        if (v != null && v.length() > 0) out.append(",\"").append(name).append("\":").append(org.json.JSONObject.quote(v.toString()));
    }

    private static void flag(StringBuilder out, String name, boolean on) { if (on) out.append(",\"").append(name).append("\":true"); }

    private String read(int display, List<AccessibilityNodeInfo> items) throws Exception {
        List<AccessibilityWindowInfo> ws = ui().getWindowsOnAllDisplays().get(display);
        StringBuilder out = new StringBuilder(), below = new StringBuilder();
        if (ws == null) return "";
        Screen s;
        synchronized (screens) { s = screens.get(display); }
        java.util.Map<AccessibilityNodeInfo, List<Integer>> drawn = drawn(s, ws.stream().map(AccessibilityWindowInfo::getRoot).filter(java.util.Objects::nonNull).toList());
        for (AccessibilityWindowInfo w : ws) {
            if (display == 0 && w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null || PKG.contentEquals(String.valueOf(root.getPackageName()))) continue;
            walk(s, root, items, out, below, drawn);
        }
        for (int i : drawn.getOrDefault(null, List.of())) out.append('~').append(s.seen[i]).append('\n');
        if (out.length() > ON_MAX) return out.substring(0, ON_MAX) + "\n(more; scroll)";
        if (below.length() == 0) return out.toString();
        String more = below.length() > BELOW_MAX ? below.substring(0, below.lastIndexOf("\n", BELOW_MAX)) + "\n(and more)" : below.toString().trim();
        return out + "\nFurther down the page, not on your screen yet (tapping one scrolls to it):\n" + more;
    }

    private static final long STILL_MS = 1_000, LOAD_MS = 8_000;
    private static final int ON_MAX = 14_000, BELOW_MAX = 4_000;

    /** Web pages list everything in them. 0: on the screen; -1: scrolled past; 1: further down. */
    private static int place(AccessibilityNodeInfo n) {
        Bundle x = n.getExtras();
        if (!x.getBoolean("AccessibilityNodeInfo.offscreen")) return 0;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        return x.getInt("AccessibilityNodeInfo.unclippedBottom", r.bottom) <= r.top ? -1 : 1;
    }

    private static CharSequence label(AccessibilityNodeInfo n) {
        CharSequence own = n.getText() != null && n.getText().length() > 0 ? n.getText() : n.getContentDescription();
        // Chrome puts a control's name here when it comes from a label beside it.
        CharSequence more = android.os.Build.VERSION.SDK_INT >= 36 ? n.getSupplementalDescription() : null;
        if (own == null || own.length() == 0) return more == null || more.length() == 0 ? null : more;
        return more == null || more.length() == 0 || own.toString().contains(more) ? own : own + ", " + more;
    }

    private static void gather(Screen s, AccessibilityNodeInfo n, StringBuilder into, java.util.Map<AccessibilityNodeInfo, List<Integer>> drawn) {
        for (int i : drawn.getOrDefault(n, List.of())) into.append(into.length() > 0 ? " " : "").append(s.seen[i]);
        for (int i = 0; i < n.getChildCount() && into.length() < 200; i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null || !c.isVisibleToUser() || c.isClickable() || c.isEditable()) continue;
            CharSequence l = label(c);
            if (l != null) into.append(into.length() > 0 ? " · " : "").append(l);
            else gather(s, c, into, drawn);
        }
    }

    /** What to call an element: its own words, or those inside it. */
    private static String name(Screen s, AccessibilityNodeInfo n, java.util.Map<AccessibilityNodeInfo, List<Integer>> drawn) {
        CharSequence own = label(n);
        if (own != null) return own.toString();
        StringBuilder in = new StringBuilder();
        gather(s, n, in, drawn);
        return in.toString();
    }

    @Override public boolean unsaid(int id) {
        screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            List<AccessibilityWindowInfo> ws = ui().getWindowsOnAllDisplays().get(id);
            boolean words = false;
            if (ws != null) for (AccessibilityWindowInfo w : ws) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                if (unsaid(root)) return true;
                List<Object[]> said = new ArrayList<>();
                words(root, said);
                words |= !said.isEmpty();
            }
            return !words;
        } catch (Exception e) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    /** A control, or a sizeable end of the tree, without a word to it. */
    private boolean unsaid(AccessibilityNodeInfo n) {
        if (!n.isVisibleToUser() || place(n) != 0) return false;
        boolean control = n.isClickable() || n.isCheckable();
        if (control && name(null, n, java.util.Map.of()).isEmpty()) return true;
        if (n.getChildCount() == 0 && label(n) == null && !String.valueOf(n.getClassName()).endsWith("ImageView")) {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (r.width() > 200 && r.height() > 40) return true;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null && unsaid(c)) return true;
        }
        return false;
    }

    @Override public void seen(int id, String[] lines, int[] boxes) {
        Screen s = screen(id);
        s.seen = lines;
        s.seenAt = boxes;
    }

    /** The lines seen in the picture that no element says, each with the innermost element it's drawn in. */
    private java.util.Map<AccessibilityNodeInfo, List<Integer>> drawn(Screen s, List<AccessibilityNodeInfo> roots) {
        java.util.Map<AccessibilityNodeInfo, List<Integer>> out = new java.util.HashMap<>();
        if (s == null || s.seen.length == 0) return out;
        List<Integer> loose = new ArrayList<>();
        List<Object[]> words = new ArrayList<>();
        for (AccessibilityNodeInfo root : roots) words(root, words);
        for (int i = 0; i < s.seen.length; i++) {
            if (saidBeside(words, s.seen[i], s.seenAt[i * 4 + 1], s.seenAt[i * 4 + 3])) continue;
            int x = (s.seenAt[i * 4] + s.seenAt[i * 4 + 2]) / 2, y = (s.seenAt[i * 4 + 1] + s.seenAt[i * 4 + 3]) / 2;
            // The smallest, since clear layers often cover everything.
            AccessibilityNodeInfo in = null;
            for (AccessibilityNodeInfo root : roots) in = smallest(root, x, y, in);
            if (in == null) loose.add(i);
            // Words in a photo aren't the app's.
            else if (!said(in) && !String.valueOf(in.getClassName()).endsWith("ImageView")) out.computeIfAbsent(in, k -> new ArrayList<>()).add(i);
        }
        if (!loose.isEmpty()) out.put(null, loose);
        return out;
    }

    /** Everything elements say, letters and digits only, with top and bottom. */
    private static void words(AccessibilityNodeInfo n, List<Object[]> into) {
        if (!n.isVisibleToUser()) return;
        CharSequence l = label(n);
        String said = l == null ? "" : letters(l);
        if (!said.isEmpty()) {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            into.add(new Object[] {said, r.top, r.bottom});
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) words(c, into);
        }
    }

    private static String letters(CharSequence s) { return s.toString().toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", ""); }

    /** Whether an element at that height says a line already, give or take an icon read as a letter. */
    private static boolean saidBeside(List<Object[]> words, String line, int top, int bottom) {
        String l = letters(line);
        if (l.isEmpty()) return true;
        for (Object[] w : words) {
            if ((Integer) w[2] < top || (Integer) w[1] > bottom) continue;
            String said = (String) w[0];
            if (said.contains(l) || (said.length() > 2 && l.contains(said) && l.length() - said.length() < 3)) return true;
        }
        return false;
    }

    /** Whether an element, or a control it's part of, has words of its own. */
    private static boolean said(AccessibilityNodeInfo n) {
        if (label(n) != null) return true;
        AccessibilityNodeInfo p = n;
        for (int i = 0; i < 8 && p != null; i++, p = p.getParent()) if (p.isClickable() && label(p) != null) return true;
        return false;
    }

    private static AccessibilityNodeInfo smallest(AccessibilityNodeInfo n, int x, int y, AccessibilityNodeInfo best) {
        Rect r = new Rect(), b = new Rect();
        n.getBoundsInScreen(r);
        if (!n.isVisibleToUser() || !r.contains(x, y)) return best;
        if (best != null) best.getBoundsInScreen(b);
        if (best == null || (long) r.width() * r.height() <= (long) b.width() * b.height()) best = n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) best = smallest(c, x, y, best);
        }
        return best;
    }

    private static boolean sideways(AccessibilityNodeInfo n) {
        boolean across = false;
        for (AccessibilityNodeInfo.AccessibilityAction a : n.getActionList()) {
            int id = a.getId();
            if (id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.getId() || id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.getId()) return false;
            across |= id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.getId() || id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.getId();
        }
        return across || String.valueOf(n.getClassName()).matches(".*(HorizontalScrollView|ViewPager)");
    }

    private static boolean hasControls(AccessibilityNodeInfo n) {
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null && c.isVisibleToUser() && (c.isClickable() || c.isEditable() || c.isScrollable() || hasControls(c))) return true;
        }
        return false;
    }

    private void walk(Screen s, AccessibilityNodeInfo n, List<AccessibilityNodeInfo> items, StringBuilder on, StringBuilder below, java.util.Map<AccessibilityNodeInfo, List<Integer>> drawn) {
        if (n == null || !n.isVisibleToUser()) return;
        int place = place(n);
        if (place < 0 && n.getChildCount() == 0) return;
        StringBuilder out = place == 0 ? on : below;
        CharSequence own = label(n);
        boolean control = n.isClickable() || n.isEditable() || n.isCheckable() || n.isLongClickable();
        boolean deeper = true;
        if (place >= 0 && (control || n.isScrollable())) {
            String l = control ? name(s, n, drawn) : own == null ? "" : own.toString();
            items.add(n);
            String kind = n.isEditable() ? "field" : n.isCheckable() ? (n.isChecked() ? "on" : "off") : control ? "button" : "list";
            out.append('[').append(items.size()).append("] ").append(kind);
            if (n.isEditable()) {
                CharSequence called = android.os.Build.VERSION.SDK_INT >= 36 && n.getSupplementalDescription() != null && n.getSupplementalDescription().length() > 0 ? n.getSupplementalDescription()
                        : n.getContentDescription() != null ? n.getContentDescription() : n.getHintText();
                boolean empty = n.isShowingHintText() || n.getText() == null || n.getText().length() == 0;
                if (called != null && called.length() > 0) out.append(" \"").append(clip(called.toString().trim(), 80)).append('"');
                out.append(n.isPassword() ? " (password)" : empty ? " (empty)" : " holds \"" + clip(n.getText().toString().replace('\n', ' '), 220) + "\"");
            }
            else if (l.length() > 0) out.append(' ').append(clip(l.replace('\n', ' '), 220));
            else if (n.getViewIdResourceName() != null) out.append(" id:").append(n.getViewIdResourceName().replaceAll(".*/", ""));
            if (!control && sideways(n)) out.append(" (sideways)");
            if (n.isSelected()) out.append(" (selected)");
            if (n.isFocused()) out.append(" (focused)");
            if (!n.isEnabled()) out.append(" (disabled)");
            out.append('\n');
            deeper = !control || hasControls(n);
        } else if (own != null && place >= 0) {
            out.append(clip(own.toString().replace('\n', ' '), 4_000)).append('\n');
        } else if (drawn.containsKey(n)) {
            for (int i : drawn.get(n)) out.append('~').append(s.seen[i]).append('\n');
        }
        if (!deeper) return;
        for (int i = 0; i < n.getChildCount() && on.length() < ON_MAX + 1_000 && below.length() < BELOW_MAX + 1_000; i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            // Texts already folded into an unlabelled control above aren't repeated.
            if (control && own == null && c != null && !c.isClickable() && !c.isEditable() && !hasControls(c)) continue;
            walk(s, c, items, on, below, drawn);
        }
    }

    @Override public Bitmap picture(int id, int maxSide) {
        Screen s = screen(id);
        synchronized (s) {
            if (s.last == null) return null;
            Image.Plane p = s.last.getPlanes()[0];
            Bitmap b = Bitmap.createBitmap(p.getRowStride() / p.getPixelStride(), s.height, Bitmap.Config.ARGB_8888);
            p.getBuffer().rewind();
            b.copyPixelsFromBuffer(p.getBuffer());
            float k = Math.min(1f, (float) maxSide / Math.max(s.width, s.height));
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.setScale(k, k);
            return Bitmap.createBitmap(b, 0, 0, s.width, s.height, m, true);
        }
    }

    /** Waits until the picture has been still for a moment. */
    private static void settle(Screen s, long maxMs) {
        long end = SystemClock.uptimeMillis() + maxMs;
        SystemClock.sleep(150);
        while (SystemClock.uptimeMillis() < end) {
            long still;
            synchronized (s) { still = SystemClock.uptimeMillis() - s.lastFrameAt; }
            if (still > 350) return;
            SystemClock.sleep(60);
        }
    }

    // ---- acting ----

    private AccessibilityNodeInfo item(Screen s, int item) {
        if (item < 1 || item > s.items.size()) throw new IllegalArgumentException("no item [" + item + "]; see the screen again");
        return s.items.get(item - 1);
    }

    /** Where an element is, once it's on the screen and has stopped moving: pages shift while they load. */
    private Rect steady(Screen s, AccessibilityNodeInfo n) {
        Rect last = null;
        int shown = 0;
        long end = SystemClock.uptimeMillis() + 5_000;
        while (true) {
            if (!n.refresh() || !n.isVisibleToUser()) throw new IllegalArgumentException("that's gone; see the screen again");
            if (place(n) != 0 && shown++ < 3 && n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId())) {
                settle(s, 1500);
                last = null;
                continue;
            }
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (!r.intersect(0, 0, s.width, s.height)) throw new IllegalArgumentException("that's off the screen; scroll to it");
            if (r.equals(last) || SystemClock.uptimeMillis() > end) return r;
            last = r;
            SystemClock.sleep(150);
        }
    }

    private void touch(Screen s, AccessibilityNodeInfo n, long ms) throws Exception {
        Rect r = steady(s, n);
        gesture(s.id, r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), ms);
    }

    private void send(int display, MotionEvent e, int mode) throws Exception {
        setDisplayId.invoke(e, display);
        inject.invoke(input, e, mode);
    }

    private void gesture(int display, float x1, float y1, float x2, float y2, long ms) throws Exception {
        long down = SystemClock.uptimeMillis();
        int steps = (int) Math.max(1, ms / 12);
        for (int i = 0; i <= steps + 1; i++) {
            float k = Math.min(1f, (float) i / steps);
            int action = i == 0 ? MotionEvent.ACTION_DOWN : i > steps ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x1 + (x2 - x1) * k, y1 + (y2 - y1) * k, 0);
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            send(display, e, i > steps ? 2 : 0);
            e.recycle();
            if (i <= steps) SystemClock.sleep(ms / steps);
        }
    }

    /** A drag that stops before letting go, so the content doesn't fly on past what hasn't been read. */
    private void drag(int display, float x1, float y1, float x2, float y2) throws Exception {
        long down = SystemClock.uptimeMillis();
        for (int i = 0; i <= 41; i++) {
            float k = Math.min(1f, i / 25f);
            MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), i == 0 ? MotionEvent.ACTION_DOWN : i > 40 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE,
                    x1 + (x2 - x1) * k + (i > 25 ? i % 2 : 0), y1 + (y2 - y1) * k, 0);
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            send(display, e, i > 40 ? 2 : 0);
            e.recycle();
            SystemClock.sleep(10);
        }
    }

    @Override public String act(int id, int ref, String action, String arg) {
        Screen s = screen(id);
        return act(s, () -> {
            AccessibilityNodeInfo n = s.kept(ref);
            if (n == null) return "error: that element is from too long ago; read the screen again";
            switch (action) {
                case "tap": touch(s, n, 40); break;
                case "hold": touch(s, n, 700); break;
                case "type": case "enter": {
                    String r = type(s, n, arg, action.equals("enter"));
                    if (r.startsWith("error")) return r;
                    break;
                }
                case "show": steady(s, n); break;
                case "down": case "up": case "left": case "right": {
                    // The app's own page turn where it has one: exact, and nothing is skipped.
                    int a = action.equals("down") || action.equals("right") ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
                    if (!n.refresh()) return "error: that's gone; read the screen again";
                    if (!n.performAction(a)) return "end";
                    break;
                }
                default: {
                    // Any other action the element says it has, by name.
                    if (!n.refresh()) return "error: that's gone; read the screen again";
                    StringBuilder has = new StringBuilder();
                    for (AccessibilityNodeInfo.AccessibilityAction x : n.getActionList()) {
                        String name = x.getLabel() != null ? x.getLabel().toString() : x.toString().replaceAll(".*ACTION_", "").replaceAll(" .*", "").toLowerCase(java.util.Locale.ROOT);
                        if (name.equalsIgnoreCase(action)) { n.performAction(x.getId()); settle(s, 1500); return "ok"; }
                        has.append(has.length() > 0 ? ", " : "").append(name);
                    }
                    return "error: it has no action called " + action + ". It has: " + has;
                }
            }
            settle(s, 1500);
            return "ok";
        });
    }

    private interface Act { String run() throws Exception; }

    private String act(Screen s, Act a) {
        s.seen = new String[0];
        return act(a);
    }

    private String act(Act a) {
        long me = Binder.clearCallingIdentity();
        try {
            return a.run();
        } catch (IllegalArgumentException e) {
            return "error: " + e.getMessage();
        } catch (Exception e) {
            return "error: " + e;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public String tapAt(int id, float x, float y, boolean longPress) {
        Screen s = screen(id);
        return act(s, () -> {
            if (x < 0 || y < 0 || x >= s.width || y >= s.height) return "error: that's off the screen";
            gesture(id, x, y, x, y, longPress ? 700 : 40);
            return "ok";
        });
    }

    @Override public String item(int id, int item) {
        Screen s = screen(id);
        return act(() -> one(s, item(s, item)));
    }

    @Override public String again(int id, int ref) {
        Screen s = screen(id);
        return act(() -> {
            AccessibilityNodeInfo n = s.kept(ref);
            return n == null || !n.refresh() ? "error: that's gone; read the screen again" : one(s, n);
        });
    }

    private String one(Screen s, AccessibilityNodeInfo n) {
        StringBuilder out = new StringBuilder();
        n.refresh();
        describe(s, n, 1, out, java.util.Map.of());
        return out.substring(0, out.length() - 2);
    }

    @Override public String type(int id, String text, boolean enter) {
        Screen s = screen(id);
        return act(s, () -> type(s, null, text, enter));
    }

    private String type(Screen s, AccessibilityNodeInfo into, String text, boolean enter) throws Exception {
        int id = s.id;
        AccessibilityNodeInfo field = null;
        if (into != null) {
            touch(s, into, 40);
            settle(s, 1500);
            field = into.refresh() && into.isEditable() ? into : null;
        }
        // e.g. a search box that opens a new page, which may still be on its way
        for (int i = 0; i < 12 && field == null; i++) {
            if (i > 0) SystemClock.sleep(250);
            field = focusedField(id);
        }
        boolean ok = false;
        if (field != null) {
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        }
        if (!ok) {
            if (field == null) return "error: no text field has focus";
            exec(List.of("input", "-d", "" + id, "text", text.replace(" ", "%s")), null, 10_000);
        }
        if (enter) {
            SystemClock.sleep(150);
            if (!field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) {
                exec(List.of("input", "-d", "" + id, "keyevent", "66"), null, 5000);
            }
        }
        return "ok";
    }

    private AccessibilityNodeInfo focusedField(int display) throws Exception {
        List<AccessibilityWindowInfo> ws = ui().getWindowsOnAllDisplays().get(display);
        if (ws == null) return null;
        for (AccessibilityWindowInfo w : ws) {
            AccessibilityNodeInfo root = w.getRoot();
            AccessibilityNodeInfo f = root == null ? null : root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (f != null && f.isEditable()) return f;
        }
        return null;
    }

    @Override public String scroll(int id, int item, String direction) {
        Screen s = screen(id);
        return act(s, () -> {
            Rect r = item > 0 ? steady(s, item(s, item)) : new Rect(0, s.height / 6, s.width, s.height * 5 / 6);
            float cx = r.exactCenterX(), cy = r.exactCenterY(), dx = r.width() * 0.35f, dy = r.height() * 0.35f;
            switch (direction) {
                case "up": drag(id, cx, cy - dy, cx, cy + dy); break;
                case "left": drag(id, cx - dx, cy, cx + dx, cy); break;
                case "right": drag(id, cx + dx, cy, cx - dx, cy); break;
                default: drag(id, cx, cy + dy, cx, cy - dy);
            }
            return "ok";
        });
    }

    @Override public String key(int id, int code) {
        Screen s = screen(id);
        return act(s, () -> { exec(List.of("input", "-d", "" + id, "keyevent", "" + code), null, 5000); return "ok"; });
    }

    @Override public void touch(int id, MotionEvent e) {
        screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            send(id, e, 0);
        } catch (Exception x) {
            System.err.println("touch: " + x);
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public String field(int id) {
        screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            AccessibilityNodeInfo f = focusedField(id);
            if (f == null) return null;
            return f.isPassword() || f.isShowingHintText() || f.getText() == null ? "" : f.getText().toString();
        } catch (Exception e) {
            return null;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    private void imePolicy(int id, int policy) {
        try {
            windows.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(windows, id, policy);
        } catch (Exception e) {
            System.err.println("ime policy: " + e);
        }
    }

    // ---- shell ----

    @Override public String shell(String run, String command, int timeoutMs) {
        checkCaller();
        long me = Binder.clearCallingIdentity();
        try {
            return exec(run == null ? List.of("sh", "-c", command) : script(command), run, timeoutMs);
        } catch (Exception e) {
            return "error: " + e;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    private static Process spawn(List<String> cmd, String run) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().remove("CLASSPATH");
        if (run != null) {
            pb.environment().put("PATH", BIN + ":" + pb.environment().get("PATH"));
            pb.environment().put("HELM_RUN", run);
            HOME.mkdirs();
            pb.directory(HOME);
        }
        Process p = pb.start();
        p.getOutputStream().close();
        return p;
    }

    private static final File HOME = new File("/data/local/tmp/helm");
    private static final File BIN = new File(HOME, "bin");

    /**
     * Commands that act on the owner's own screen, which is theirs alone. An
     * agent's scripts find these in place of the real ones.
     */
    private static void guard() throws Exception {
        BIN.mkdirs();
        String theirs = "echo \"error: $0 would act on the owner's own screen, so it's not allowed. ";
        String start = "case \" $* \" in *SKIP_UI\\ true*) exec /system/bin/cmd activity \"$@\";; esac\n" + theirs + "Use the open tool: it opens apps and links on yours.\"; exit 1\n";
        put("input", theirs + "Use tap (by number, or x and y from your last picture), type, scroll and back.\"; exit 1\n");
        put("screencap", theirs + "Use look.\"; exit 1\n");
        put("screenrecord", theirs + "Use look.\"; exit 1\n");
        put("uiautomator", theirs + "Use see.\"; exit 1\n");
        put("monkey", theirs + "Use the open tool.\"; exit 1\n");
        put("am", "case \"$1\" in start|start-activity|start-in-vsync|to-app-uri|stack|task|display) ;; *) exec /system/bin/cmd activity \"$@\";; esac\n" + start);
        put("cmd", "case \"$1 $2\" in input*) exec " + BIN + "/input;; \"activity start\"|\"activity start-activity\"|\"activity start-in-vsync\"|\"activity stack\"|\"activity task\") shift; exec " + BIN + "/am \"$@\";;\n"
                + "statusbar*) " + theirs.replace("$0", "cmd statusbar") + "\"; exit 1;; esac\nexec /system/bin/cmd \"$@\"\n");
        for (String x : new String[] {"curl", "wget"}) put(x, "echo \"error: there's no $0 on the phone. Use http(url) in js, or $0 in linux.\"; exit 127\n");
        for (String x : new String[] {"python3", "python", "sqlite3", "jq", "node"}) put(x, "echo \"error: there's no $0 on the phone. Use js, or $0 in linux.\"; exit 127\n");
    }

    private static void put(String name, String body) throws Exception {
        File f = new File(BIN, name);
        try (java.io.FileWriter w = new java.io.FileWriter(f)) { w.write("#!/system/bin/sh\n" + body.replace("$0", name)); }
        f.setExecutable(true, false);
    }

    /** The same commands by their full names, or in some other way around {@link #guard}. */
    private static final java.util.regex.Pattern AROUND =
            java.util.regex.Pattern.compile("/(system|apex|vendor)/\\S*bin/(input|am|cmd|screencap|screenrecord|uiautomator|monkey|app_process)\\b|\\bservice\\s+call\\s+(input|activity|window)|\\bapp_process|\\b(un)?set\\s+PATH|\\bPATH=|\\benv\\s+-i|/dev/input|\\bsendevent\\b");

    private static List<String> script(String command) {
        java.util.regex.Matcher m = AROUND.matcher(command);
        if (!m.find()) return List.of("sh", "-c", command);
        return List.of("sh", "-c", "printf \"error: '%s' isn't allowed: it could act on the owner's own screen. Use the screen tools for yours.\\036126\" \"$1\"; exit 126", "sh", m.group().trim());
    }

    @Override public ParcelFileDescriptor shellStream(String run, String command, int timeoutMs) {
        checkCaller();
        long me = Binder.clearCallingIdentity();
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            Process p = spawn(run == null ? List.of("sh", "-c", command) : script(command), run);
            Thread t = new Thread(() -> {
                try (InputStream in = p.getInputStream(); java.io.OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    in.transferTo(out);
                } catch (Exception ignored) {} // reader gone, or killed
            });
            t.start();
            frames.postDelayed(p::destroyForcibly, timeoutMs);
            return pipe[0];
        } catch (Exception e) {
            throw new IllegalStateException(e.toString());
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public String writeFile(String path, ParcelFileDescriptor data) {
        checkCaller();
        File f = path.startsWith("/") ? new File(path) : new File(HOME, path);
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(data); java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            in.transferTo(out);
            return "ok";
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    private static final int OUT_MAX = 12_000;

    private static String exec(List<String> cmd, String run, long timeoutMs) throws Exception {
        Process p = spawn(cmd, run);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            try (InputStream in = p.getInputStream()) {
                for (int n; (n = in.read(buf)) > 0; ) synchronized (out) { if (out.size() < 1 << 20) out.write(buf, 0, n); }
            } catch (Exception ignored) {}
        });
        t.setDaemon(true);
        t.start();
        boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (done) t.join(500); // a background child may keep the pipe open
        String s;
        synchronized (out) { s = new String(out.toByteArray(), StandardCharsets.UTF_8).trim(); }
        if (s.length() > OUT_MAX) s = s.substring(0, OUT_MAX / 2) + "\n… " + (s.length() - OUT_MAX) + " characters left out …\n" + s.substring(s.length() - OUT_MAX / 2);
        if (!done) return s + "\n(still running after " + timeoutMs / 1000 + " s)";
        return p.exitValue() == 0 ? s : s + "\n(exit " + p.exitValue() + ")";
    }

    /** Finds a run's processes by the variable they inherit, so detached ones are caught too. */
    @Override public void stopRun(String run) {
        checkCaller();
        byte[] want = ("HELM_RUN=" + run + "\0").getBytes(StandardCharsets.UTF_8);
        File[] procs = new File("/proc").listFiles((d, n) -> n.matches("\\d+"));
        if (procs == null) return;
        for (File d : procs) {
            try (FileInputStream in = new FileInputStream(new File(d, "environ"))) {
                String env = "\0" + new String(in.readAllBytes(), StandardCharsets.ISO_8859_1) + "\0";
                if (env.contains("\0" + new String(want, StandardCharsets.ISO_8859_1))) android.os.Process.killProcess(Integer.parseInt(d.getName()));
            } catch (Exception ignored) {} // not ours to read, or gone
        }
    }

    @Override public void quit() {
        checkCaller();
        releaseAll();
        System.exit(0);
    }

    private static String clip(String s, int max) { return s.length() <= max ? s : s.substring(0, max) + "…"; }
}
