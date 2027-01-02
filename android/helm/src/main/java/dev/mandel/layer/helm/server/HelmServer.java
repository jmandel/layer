package dev.mandel.layer.helm.server;

import android.annotation.SuppressLint;
import android.app.UiAutomation;
import android.content.AttributionSource;
import android.content.ClipData;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.view.accessibility.AccessibilityEvent;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.Display;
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
    public static final int VERSION = 34;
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
    private final SparseArray<Mirror> mirrors = new SparseArray<>();
    private final Paint blitPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private int nextMirror = 1;
    private int helmUid = -1;
    private volatile IHelmListener listener;
    private UiAutomation ui;

    private final Object input;
    private final Method inject;
    private final Method setDisplayId;
    private final Object tasks; // IActivityTaskManager
    private final Object windows; // IWindowManager
    private final Object power; // IPowerManager
    private final Object dreams; // IDreamManager

    /** One hidden display, its latest frame, and what the model last read. */
    private static final class Screen {
        int id, width, height, dpi;
        VirtualDisplay display;
        ImageReader reader;
        Image last;
        Bitmap blitBitmap;
        long lastFrameAt;
        long lastBlitAt;
        boolean blitPending;
        long parkedUntil; // uptime, guarded by ownership; zero while active
        volatile Reading reading = new Reading(List.of());
        final List<Integer> taskIds = new ArrayList<>();
        volatile Transfer transfer;
        volatile boolean taken;
        volatile String preview = "Unknown";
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

    private final CallBridge callBridge;

    private HelmServer(Context ctx, Context shellPkgCtx) throws Exception {
        callBridge = new CallBridge(shellPkgCtx, () -> listener);
        this.ctx = ctx;
        Constructor<DisplayManager> c = DisplayManager.class.getDeclaredConstructor(Context.class);
        c.setAccessible(true);
        displays = c.newInstance(ctx);
        HandlerThread t = new HandlerThread("frames");
        t.start();
        frames = new Handler(t.getLooper());
        HandlerThread observer = new HandlerThread("screen-watch");
        observer.start();
        signals = new Handler(observer.getLooper());
        Class<?> im = Class.forName("android.hardware.input.InputManagerGlobal");
        input = im.getMethod("getInstance").invoke(null);
        inject = im.getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplayId = InputEvent.class.getMethod("setDisplayId", int.class);
        tasks = service("activity_task", "android.app.IActivityTaskManager");
        windows = service("window", "android.view.IWindowManager");
        power = service("power", "android.os.IPowerManager");
        Object d = null;
        try { d = service("dreams", "android.service.dreams.IDreamManager"); } catch (Exception ignored) {}
        dreams = d;
    }

    static Object service(String name, String type) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        return Class.forName(type + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object activityThread = at.getMethod("systemMain").invoke(null);
        Context system = (Context) at.getMethod("getSystemContext").invoke(activityThread);
        Context shellPkgCtx = system.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
        AttributionSource source = new AttributionSource.Builder(android.os.Process.myUid())
                .setPackageName("com.android.shell").build();
        // Android 17 audio services also consult the initial application's ContextImpl.
        java.lang.reflect.Field initial = at.getDeclaredField("mInitialApplication");
        initial.setAccessible(true);
        ContextWrapper app = (ContextWrapper) initial.get(activityThread);
        for (Context base : new Context[]{system, app == null ? null : app.getBaseContext(), shellPkgCtx}) {
            if (base == null) continue;
            for (String name : new String[]{"mOpPackageName", "mBasePackageName", "mAttributionSource"}) {
                try {
                    java.lang.reflect.Field field = base.getClass().getDeclaredField(name);
                    field.setAccessible(true);
                    field.set(base, name.equals("mAttributionSource") ? source : "com.android.shell");
                } catch (NoSuchFieldException ignored) { /* Older ContextImpl */ }
            }
        }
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
        HelmServer server = new HelmServer(shell, shellPkgCtx);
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
            if (s == null || s.taken) throw new IllegalArgumentException("no such screen");
            return s;
        }
    }

    // ---- screens ----

    @Override public int version() { return VERSION; }

    @Override public void setListener(IHelmListener l) {
        checkCaller();
        synchronized (ownership) {
            clearWatch(null, null);
            listener = l;
            try {
                l.asBinder().linkToDeath(() -> {
                    synchronized (ownership) {
                        if (listener == l) { listener = null; releaseAll(); }
                    }
                }, 0);
            } catch (Exception e) {
                listener = null;
                releaseAll();
            }
        }
    }

    private final Object watchLock = new Object();
    private final Handler signals;
    private ScreenWatch watch;

    private final class ScreenWatch implements Runnable {
        final Screen screen;
        final String token;
        final IHelmListener target;
        final String pkg;
        final ScreenSignal signal = new ScreenSignal();
        ScreenWatch(Screen s, String token, String pkg) {
            screen = s;
            this.token = token;
            this.pkg = pkg;
            target = java.util.Objects.requireNonNull(listener);
        }
        @Override public void run() {
            synchronized (watchLock) {
                if (watch != this || SystemClock.uptimeMillis() < signal.due) return;
                signal.delivered();
                signals.removeCallbacks(this);
            }
            try { target.onScreenDirty(screen.id, token); } catch (Exception ignored) {}
        }
    }

    private static final int DIRTY = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        | AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED | AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        | AccessibilityEvent.TYPE_WINDOWS_CHANGED;

    private void dirty(int display) {
        synchronized (watchLock) {
            if (watch == null || watch.screen.id != display) return;
            long now = SystemClock.uptimeMillis();
            if (watch.signal.due > 0 && watch.signal.due <= now) return;
            long due = watch.signal.dirty(now);
            signals.removeCallbacks(watch);
            signals.postAtTime(watch, due);
        }
    }

    private ScreenWatch clearWatch(Screen screen, String token) {
        synchronized (watchLock) {
            ScreenWatch old = watch;
            if (old == null || (screen != null && screen != old.screen)
                    || (token != null && !token.equals(old.token))) return null;
            watch = null;
            signals.removeCallbacks(old);
            return old;
        }
    }

    @Override public void startScreenWatch(int id, String token) {
        Screen s = screen(id);
        if (id <= 0 || token == null || token.length() != 36 ||
                !java.util.UUID.fromString(token).toString().equals(token)) throw new IllegalArgumentException();
        long me = Binder.clearCallingIdentity();
        try { ui(); } catch (Exception e) { throw new IllegalStateException(e); }
        finally { Binder.restoreCallingIdentity(me); }
        synchronized (ownership) {
            if (screen(id) != s || s.transfer != null || s.taken) throw new IllegalStateException();
            String pkg = topApp(id);
            if (pkg == null || PKG.equals(pkg)) throw new IllegalStateException("Unknown foreground app");
            synchronized (watchLock) {
                if (watch == null) watch = new ScreenWatch(s, token, pkg);
                else if (watch.screen != s || !watch.token.equals(token))
                    throw new IllegalStateException("Already watching another screen");
            }
        }
    }

    @Override public void stopScreenWatch(int id, String token) {
        checkCaller();
        synchronized (screens) {
            if (token != null && screens.get(id) != null) clearWatch(screens.get(id), token);
        }
    }

    @Override public void resetScreenReading(int id) {
        Screen s = screen(id);
        synchronized (s) {
            s.reading = new Reading(List.of());
            s.kept.clear();
        }
    }

    private static final String UNAVAILABLE = "{\"error\":\"unavailable\"}";

    @Override public String snapshotScreenText(int id) {
        Screen s = screen(id);
        if (id <= 0 || s.transfer != null || s.taken) return UNAVAILABLE;
        String app = topApp(id);
        if (app == null || PKG.equals(app)) return UNAVAILABLE;
        long me = Binder.clearCallingIdentity();
        String result;
        try {
            List<AccessibilityWindowInfo> ws = ui().getWindowsOnAllDisplays().get(id);
            if (ws == null) return UNAVAILABLE;
            ScreenSignal.Text text = new ScreenSignal.Text();
            boolean found = false;
            for (AccessibilityWindowInfo w : ws) {
                if (w.getDisplayId() != id || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null || !ScreenSignal.window(id, w.getDisplayId(), app, root.getPackageName(), PKG)) continue;
                found = true;
                if (!collect(root, text, 0)) break;
            }
            if (!found) return UNAVAILABLE;
            result = text.encode(app);
        } catch (Exception e) { return UNAVAILABLE; }
        finally { Binder.restoreCallingIdentity(me); }
        synchronized (ownership) {
            return screen(id) == s && s.transfer == null && !s.taken && app.equals(topApp(id)) ? result : UNAVAILABLE;
        }
    }

    private boolean collect(AccessibilityNodeInfo node, ScreenSignal.Text text, int depth) {
        if (!text.visit()) return false;
        if (node == null || !ScreenSignal.readable(node.isPassword(), node.getPackageName(), PKG)) return true;
        if (node.isVisibleToUser()) {
            text.startNode();
            text.add(node.getText());
            text.add(node.getContentDescription());
            text.add(node.getStateDescription());
        }
        if (depth >= 128) { text.truncated = true; return false; }
        for (int i = 0; i < node.getChildCount(); i++)
            if (!collect(node.getChild(i), text, depth+1)) return false;
        return true;
    }

    // Adding a display group while dreaming can wake the physical lock screen.
    // Serialize the sleep, display creation and eventual dream restart in that order.
    private final Object dreamLock = new Object();
    private boolean resumeDreamPending;
    private boolean dreamUserWoke;
    private boolean listeningForWake;
    private final Runnable restoreDream = this::restoreDream;

    private boolean isInteractive() throws ReflectiveOperationException {
        return (boolean) power.getClass().getMethod("isInteractive").invoke(power);
    }

    private boolean isDisplayInteractive(int id) throws ReflectiveOperationException {
        try {
            return (boolean) power.getClass().getMethod("isDisplayInteractive", int.class).invoke(power, id);
        } catch (NoSuchMethodException unavailable) {
            return isInteractive();
        }
    }

    private boolean isScreensaverActive() throws ReflectiveOperationException {
        return dreams != null && (boolean) dreams.getClass().getMethod("isDreaming").invoke(dreams)
                && isDisplayInteractive(0);
    }

    private boolean ownerPanelOff() {
        Display owner = displays.getDisplay(0);
        return owner != null && owner.getState() == Display.STATE_OFF;
    }

    private boolean display0Off() throws ReflectiveOperationException {
        return ownerPanelOff() && !isDisplayInteractive(0);
    }

    private final DisplayManager.DisplayListener ownerDisplay = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayRemoved(int id) { onDisplayChanged(id); }
        @Override public void onDisplayChanged(int id) {
            if (id != 0) return;
            synchronized (dreamLock) {
                if (resumeDreamPending && !ownerPanelOff()) {
                    dreamUserWoke = true;
                    cancelDreamRestore();
                }
            }
        }
    };

    private void stopListeningForWake() {
        if (listeningForWake) {
            displays.unregisterDisplayListener(ownerDisplay);
            listeningForWake = false;
        }
    }

    private void cancelDreamRestore() {
        frames.removeCallbacks(restoreDream);
        resumeDreamPending = false;
        stopListeningForWake();
    }

    private void prepareDream() throws ReflectiveOperationException {
        frames.removeCallbacks(restoreDream);
        if (!isScreensaverActive()) return;
        dreamUserWoke = false;
        long now = SystemClock.uptimeMillis();
        // GO_TO_SLEEP_REASON_APPLICATION, GO_TO_SLEEP_FLAG_NO_DOZE
        try {
            power.getClass().getMethod("goToSleepWithDisplayId", int.class, long.class, int.class, int.class)
                    .invoke(power, 0, now, 0, 1);
        } catch (NoSuchMethodException unavailable) {
            power.getClass().getMethod("goToSleep", long.class, int.class, int.class).invoke(power, now, 0, 1);
        }
        long deadline = SystemClock.uptimeMillis() + 2_000;
        while (!display0Off()) {
            if (SystemClock.uptimeMillis() >= deadline) {
                if (isScreensaverActive()) throw new IllegalStateException("Screensaver did not sleep safely");
                return;
            }
            SystemClock.sleep(25);
        }
        if (!listeningForWake) {
            displays.registerDisplayListener(ownerDisplay, frames);
            listeningForWake = true;
        }
        resumeDreamPending = true;
        // A wake during listener registration won't necessarily generate a callback.
        if (!display0Off()) {
            dreamUserWoke = true;
            cancelDreamRestore();
            if (isScreensaverActive()) throw new IllegalStateException("Screensaver restarted during sleep");
        }
    }

    private boolean noScreens() {
        synchronized (screens) { return screens.size() == 0; }
    }

    private void scheduleDreamRestore() {
        synchronized (dreamLock) {
            if (!resumeDreamPending || !noScreens()) return;
            frames.removeCallbacks(restoreDream);
            frames.postDelayed(restoreDream, 2_500);
        }
    }

    private void restoreDream() {
        synchronized (dreamLock) {
            if (!resumeDreamPending || dreamUserWoke || !noScreens()) return;
            stopListeningForWake();
            try {
                // PowerGroup removal trails VirtualDisplay.release(). Never dream while globally awake.
                long deadline = SystemClock.uptimeMillis() + 2_000;
                while (isInteractive()) {
                    if (SystemClock.uptimeMillis() >= deadline || !ownerPanelOff()) return;
                    SystemClock.sleep(25);
                }
                if (noScreens() && !dreamUserWoke && display0Off() && !isInteractive()) {
                    dreams.getClass().getMethod("dream").invoke(dreams);
                }
            } catch (Exception e) {
                System.err.println("dream restore: " + e);
            } finally {
                resumeDreamPending = false;
            }
        }
    }

    @Override public int createScreen(int width, int height, int dpi) {
        checkCaller();
        evictParked();
        long me = Binder.clearCallingIdentity();
        try {
            synchronized (dreamLock) {
                try {
                    prepareDream();
                    return createHiddenDisplay(width, height, dpi);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Could not verify screensaver safety", e);
                } finally {
                    // A failed display allocation must not strand a sleeping screensaver.
                    scheduleDreamRestore();
                }
            }
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    private int createHiddenDisplay(int width, int height, int dpi) {
        Screen s = new Screen();
        s.width = width;
        s.height = height;
        s.dpi = dpi;
        s.reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        s.reader.setOnImageAvailableListener(r -> {
            synchronized (s) {
                Image i;
                try { i = r.acquireLatestImage(); } catch (IllegalStateException e) { return; }
                if (i == null) return;
                if (s.last != null) s.last.close();
                s.last = i;
                s.lastFrameAt = SystemClock.uptimeMillis();
                String preview = hasPixels(i, width, height) ? "Visible" : "Unavailable";
                if (!preview.equals(s.preview)) {
                    s.preview = preview;
                    IHelmListener l = listener;
                    if (l != null) try { l.onPreview(s.id, preview); } catch (android.os.RemoteException ignored) {}
                }
                List<Mirror> active = mirrorsFor(s.id);
                if (!active.isEmpty()) {
                    long elapsed = s.lastFrameAt - s.lastBlitAt;
                    if (elapsed >= 33L) {
                        s.lastBlitAt = s.lastFrameAt;
                        s.blitPending = false;
                        blitToMirrors(s, i, active);
                    } else if (!s.blitPending) {
                        s.blitPending = true;
                        frames.postDelayed(() -> {
                            synchronized (s) {
                                s.blitPending = false;
                                if (s.last == null) return;
                                List<Mirror> pending = mirrorsFor(s.id);
                                if (!pending.isEmpty()) {
                                    s.lastBlitAt = SystemClock.uptimeMillis();
                                    blitToMirrors(s, s.last, pending);
                                }
                            }
                        }, 33L - elapsed);
                    }
                }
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
    }

    @Override public void parkScreen(int id, long ttlMs) {
        checkCaller();
        if (ttlMs <= 0) throw new IllegalArgumentException("invalid parking duration");
        synchronized (ownership) {
            Screen s = screen(id);
            if (s.transfer != null || s.parkedUntil != 0) throw new IllegalStateException();
            evictParked();
            s.parkedUntil = SystemClock.uptimeMillis() + Math.min(ttlMs, 75_000L);
        }
    }

    // A new display or app launch takes precedence over the one idle display.
    private void evictParked() {
        synchronized (ownership) {
            Screen parked = null;
            synchronized (screens) {
                for (int i = 0; i < screens.size(); i++) {
                    Screen s = screens.valueAt(i);
                    if (s.parkedUntil != 0) { parked = s; break; }
                }
            }
            if (parked != null) releaseScreen(parked.id);
        }
    }

    @Override public boolean unparkScreen(int id) {
        checkCaller();
        synchronized (ownership) {
            Screen s;
            synchronized (screens) { s = screens.get(id); }
            if (s == null || s.parkedUntil == 0) return false;
            // The owner may have taken the app since the last watch tick.
            long me = Binder.clearCallingIdentity();
            try {
                if (!s.taken && s.transfer == null && !ownerTookTask(s) &&
                        SystemClock.uptimeMillis() < s.parkedUntil) {
                    s.parkedUntil = 0;
                    return true;
                }
            } catch (Exception e) {
                System.err.println("unpark: " + e);
            } finally {
                Binder.restoreCallingIdentity(me);
            }
            releaseScreen(id);
            return false;
        }
    }

    private boolean ownerTookTask(Screen s) throws Exception {
        for (Object t : rootTasks(0)) {
            int task = (Integer) field(t, "taskId");
            synchronized (s.taskIds) { if (s.taskIds.contains(task)) return true; }
        }
        return false;
    }

    @Override public void releaseScreen(int id) {
        synchronized (ownership) {
            checkCaller();
            Screen s;
            synchronized (screens) {
                s = screens.get(id);
                screens.remove(id);
            }
            if (s != null) {
                close(s);
                scheduleDreamRestore();
            }
        }
    }

    private void close(Screen s) {
        clearWatch(s, null);
        releaseMirrorsFor(s.id);
        long me = Binder.clearCallingIdentity();
        try {
            s.display.release();
            synchronized (s) {
                if (s.last != null) s.last.close();
                s.last = null;
                if (s.blitBitmap != null) s.blitBitmap.recycle();
                s.blitBitmap = null;
                s.reader.close();
            }
            synchronized (screens) { if (screens.size() == 0) reader(false); }
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public ParcelFileDescriptor[] callOpen(String id, String number) {
        checkCaller();
        long token = Binder.clearCallingIdentity();
        try { return callBridge.open(id, number); }
        finally { Binder.restoreCallingIdentity(token); }
    }

    @Override public String callSetControl(String id, boolean output, boolean listen, boolean mic) {
        checkCaller();
        long token = Binder.clearCallingIdentity();
        try { return callBridge.control(id, output, listen, mic); }
        finally { Binder.restoreCallingIdentity(token); }
    }

    @Override public String callFlush(String id, long epoch) {
        checkCaller();
        long token = Binder.clearCallingIdentity();
        try { return callBridge.flush(id, epoch); }
        finally { Binder.restoreCallingIdentity(token); }
    }

    @Override public String callHangup(String id) {
        checkCaller();
        long token = Binder.clearCallingIdentity();
        try { return callBridge.hangup(id); }
        finally { Binder.restoreCallingIdentity(token); }
    }

    @Override public String callState(String id) {
        checkCaller();
        return callBridge.state(id);
    }

    @Override public ParcelFileDescriptor[] callAttach(String id, boolean agentOutput) {
        checkCaller();
        long token = Binder.clearCallingIdentity();
        try { return callBridge.attach(id, agentOutput); }
        finally { Binder.restoreCallingIdentity(token); }
    }

    @Override public String callDetach(String id) {
        checkCaller();
        long token = Binder.clearCallingIdentity();
        try { return callBridge.detach(id); }
        finally { Binder.restoreCallingIdentity(token); }
    }

    private void releaseAll() {
        callBridge.onHelmDied();
        synchronized (ownership) {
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
            scheduleDreamRestore();
        }
    }

    private static final class Mirror {
        final int screenId;
        final Surface surface;
        final int width, height;
        volatile boolean closed;

        Mirror(int screenId, Surface surface, int width, int height) {
            this.screenId = screenId;
            this.surface = surface;
            this.width = width;
            this.height = height;
        }

        synchronized void release() {
            if (closed) return;
            closed = true;
            try { surface.release(); } catch (Throwable ignored) {}
        }
    }

    private List<Mirror> mirrorsFor(int screenId) {
        List<Mirror> out = new ArrayList<>();
        synchronized (mirrors) {
            for (int i = 0; i < mirrors.size(); i++) {
                Mirror m = mirrors.valueAt(i);
                if (m.screenId == screenId && !m.closed) out.add(m);
            }
        }
        return out;
    }

    private void releaseMirrorsFor(int screenId) {
        List<Mirror> dead = new ArrayList<>();
        synchronized (mirrors) {
            for (int i = mirrors.size() - 1; i >= 0; i--) {
                Mirror m = mirrors.valueAt(i);
                if (m.screenId == screenId) {
                    mirrors.removeAt(i);
                    dead.add(m);
                }
            }
        }
        for (Mirror m : dead) m.release();
    }

    /** Caller holds `synchronized (s)`. Reuses one ARGB bitmap and blits onto every attached preview Surface. */
    private void blitToMirrors(Screen s, Image img, List<Mirror> targets) {
        if (img == null || targets.isEmpty()) return;
        Image.Plane p = img.getPlanes()[0];
        int rowWidth = p.getRowStride() / p.getPixelStride();
        if (rowWidth <= 0 || s.height <= 0) return;
        if (s.blitBitmap == null || s.blitBitmap.isRecycled() ||
                s.blitBitmap.getWidth() != rowWidth || s.blitBitmap.getHeight() != s.height) {
            if (s.blitBitmap != null) s.blitBitmap.recycle();
            s.blitBitmap = Bitmap.createBitmap(rowWidth, s.height, Bitmap.Config.ARGB_8888);
        }
        p.getBuffer().rewind();
        s.blitBitmap.copyPixelsFromBuffer(p.getBuffer());
        Rect src = new Rect(0, 0, s.width, s.height);
        for (Mirror m : targets) {
            synchronized (m) {
                if (m.closed || !m.surface.isValid()) continue;
                try {
                    Canvas c = m.surface.lockCanvas(null);
                    try {
                        c.drawBitmap(s.blitBitmap, src, new Rect(0, 0, m.width, m.height), blitPaint);
                    } finally {
                        m.surface.unlockCanvasAndPost(c);
                    }
                } catch (IllegalArgumentException | IllegalStateException e) {
                    m.release();
                }
            }
        }
    }

    @Override public int mirror(int id, Surface surface, int width, int height) {
        Screen s = screen(id);
        Mirror m = new Mirror(id, surface, Math.max(1, width), Math.max(1, height));
        int token;
        synchronized (mirrors) {
            token = nextMirror++;
            mirrors.put(token, m);
        }
        // Paint the latest captured frame immediately so static hidden screens appear without waiting.
        frames.post(() -> {
            synchronized (s) {
                if (s.last != null && !m.closed) blitToMirrors(s, s.last, List.of(m));
            }
        });
        return token;
    }

    @Override public void unmirror(int token) {
        checkCaller();
        Mirror m;
        synchronized (mirrors) {
            m = mirrors.get(token);
            mirrors.remove(token);
        }
        if (m != null) m.release();
    }

    // ---- apps ----

    // A different run can finish while am start is in flight.
    private boolean conflicts(int id, int on) {
        if (id == on) return false;
        synchronized (ownership) {
            Screen other;
            synchronized (screens) { other = screens.get(on); }
            if (other == null) return false;
            if (other.parkedUntil == 0) return true;
            releaseScreen(on);
            return false;
        }
    }

    @Override public String open(int id, String[] intent, String pkg) {
        Screen s = screen(id);
        evictParked();
        long me = Binder.clearCallingIdentity();
        try {
            s.reading = new Reading(List.of());
            for (String x : intent) if (x.startsWith("--display") || x.equals("--user")) return "error: " + x + " isn't allowed";
            if (PKG.equals(pkg)) return "error: that's Helm itself";
            if (pkg != null && reserved(pkg)) return "error: the owner has that app on the phone";
            if (pkg != null && pkg.equals(ownerApp())) return "error: the owner is using that app right now; do something else or ask";
            if (pkg != null) {
                for (Object t : (List<?>) tasks.getClass().getMethod("getAllRootTaskInfos").invoke(tasks)) {
                    android.content.ComponentName base = (android.content.ComponentName) field(t, "baseActivity");
                    if (base == null || !pkg.equals(base.getPackageName())) continue;
                    int on = (Integer) field(t, "displayId");
                    if (conflicts(id, on)) return "error: another of your chats is using that app; wait, or do something else first";
                }
            }
            List<String> cmd = new ArrayList<>(List.of("am", "start", "-W", "--display", "" + id));
            cmd.addAll(List.of(intent));
            String out = exec(cmd, null, 15_000);
            if (out.contains("Error") || out.contains("Exception")) return "error: " + clip(out, 400);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^Activity: ([\\w.]+)/").matcher(out);
            String arrived = arrived(s, m.find() ? m.group(1) : pkg);
            if (arrived != null) {
                System.err.println("open: destination did not arrive");
                return "error: " + arrived;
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
        evictParked();
        long me = Binder.clearCallingIdentity();
        try {
            for (Object t : rootTasks(0)) {
                android.content.ComponentName base = (android.content.ComponentName) field(t, "baseActivity");
                if (base == null || !pkg.equals(base.getPackageName()) || (Boolean) field(t, "visible")) continue;
                int task = (Integer) field(t, "taskId");
                synchronized (ownership) {
                    if (reserved(pkg) || location(task) != 0) return false;
                    tasks.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class).invoke(tasks, task, id);
                }
                synchronized (s.taskIds) { s.taskIds.add(task); }
                drawn(s);
                SystemClock.sleep(1000); // its first picture is blank
                settle(s, 3000);
                // Prime item refs on the restored display so an immediate ui.tap(N) on a follow-up turn works.
                long primeEnd = SystemClock.uptimeMillis() + 1500;
                while (true) {
                    try {
                        Reading now = new Reading(elements(id));
                        s.reading = now;
                        if (!now.getEmpty() || SystemClock.uptimeMillis() >= primeEnd) break;
                    } catch (Exception ignored) {
                        break;
                    }
                    SystemClock.sleep(200);
                }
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

    /**
     * Makes sure an app just started is on this screen. One that was open before
     * can stay on the display it was on, even one that's closing; then it's
     * brought over, unless someone is using it there. Null once it's here, or why not.
     */
    private String arrived(Screen s, String pkg) throws Exception {
        for (int i = 0; i < 25; i++) {
            for (Object t : rootTasks(s.id)) {
                android.content.ComponentName top = (android.content.ComponentName) field(t, "topActivity");
                if (top != null && (pkg == null || pkg.equals(top.getPackageName()) || (Boolean) field(t, "visible"))) return null;
            }
            if (pkg != null && i % 5 == 4) for (Object t : (List<?>) tasks.getClass().getMethod("getAllRootTaskInfos").invoke(tasks)) {
                android.content.ComponentName base = (android.content.ComponentName) field(t, "baseActivity");
                if (base == null || !pkg.equals(base.getPackageName())) continue;
                int on = (Integer) field(t, "displayId");
                if (on == 0 && (Boolean) field(t, "visible")) return "the owner is using that app right now; do something else or ask";
                if (conflicts(s.id, on)) return "another of your chats is using that app; wait, or do something else first";
                System.err.println("bringing over " + pkg + " from display " + on);
                synchronized (ownership) {
                    if (reserved(pkg)) return "the owner has that app on the phone";
                    int task = (Integer) field(t, "taskId");
                    if (location(task) != on) continue;
                    tasks.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class).invoke(tasks, task, s.id);
                }
                break;
            }
            SystemClock.sleep(200);
        }
        return "it was started, but didn't come up on your screen; try again";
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
     * the main display. Active screens show it inside Helm. Parked screens yield to the owner.
     */
    private void watchOwner() {
        while (true) {
            SystemClock.sleep(400);
            synchronized (ownership) {
                List<Screen> all = new ArrayList<>();
                synchronized (screens) { for (int i = 0; i < screens.size(); i++) all.add(screens.valueAt(i)); }
                // Never pull a parked task back or launch Helm over the owner.
                for (var it = all.iterator(); it.hasNext();) {
                    Screen s = it.next();
                    if (s.parkedUntil == 0) continue;
                    try {
                        if (SystemClock.uptimeMillis() >= s.parkedUntil || ownerTookTask(s)) {
                            it.remove();
                            releaseScreen(s.id);
                        }
                    } catch (Exception e) {
                        System.err.println("parked screen: " + e);
                    }
                }
                if (all.isEmpty()) continue;
                if (SystemClock.uptimeMillis() - keptAwakeAt > 4_000) {
                    keptAwakeAt = SystemClock.uptimeMillis();
                    for (Screen s : all) if (s.parkedUntil == 0) keepAwake(s.id);
                }
                try {
                    for (Screen s : all) if (s.transfer == null) trackTasks(s);
                    for (Object t : rootTasks(0)) {
                        if (!(Boolean) field(t, "visible")) continue;
                        int task = (Integer) field(t, "taskId");
                        if (all.stream().anyMatch(s -> s.transfer != null && s.transfer.task == task)) continue;
                        for (Screen s : all) {
                            if (s.transfer != null || s.parkedUntil != 0) continue;
                            boolean ours;
                            synchronized (s.taskIds) { ours = s.taskIds.contains(task); }
                            if (s.taken) continue;
                            if (!ours) {
                                android.content.ComponentName top = (android.content.ComponentName) field(t, "topActivity");
                                synchronized (watchLock) {
                                    if (watch == null || watch.screen != s || top == null ||
                                            !watch.pkg.equals(top.getPackageName())) continue;
                                }
                            }
                            ScreenWatch old = clearWatch(s, null);
                            if (old != null) {
                                s.taken = true;
                                old.target.onWatchTaken(s.id, old.token);
                                continue;
                            }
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
    }

    private long keptAwakeAt;

    /**
     * Hidden screens sleep on the phone's own timeout, and an app on a
     * sleeping screen stops. Counting as use keeps just that screen on; the
     * owner's screen can be off and locked meanwhile.
     */
    private void keepAwake(int id) {
        try {
            long now = SystemClock.uptimeMillis();
            power.getClass().getMethod("userActivity", int.class, long.class, int.class, int.class).invoke(power, id, now, 0, 0);
            android.view.Display d = displays.getDisplay(id);
            if (d != null && d.getState() == android.view.Display.STATE_OFF) {
                // Never run `input -d <id> keyevent KEYCODE_WAKEUP`: PhoneWindowManager ignores -d
                // and wakes DEFAULT_DISPLAY (the physical screen). Only wake this display group if supported.
                try {
                    power.getClass()
                            .getMethod("wakeUpWithDisplayId", long.class, int.class, String.class, String.class, int.class)
                            .invoke(power, now, 2 /* WAKE_REASON_APPLICATION */, "helm", "com.android.shell", id);
                } catch (NoSuchMethodException ignored) {
                    // Older/variant signature; userActivity above already keeps active virtual displays awake.
                }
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
        i.eventTypes |= DIRTY | AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED;
        u.setServiceInfo(i);
        SystemClock.sleep(500);
        // Toasts are gone before the screen is next read.
        u.setOnAccessibilityEventListener(e -> {
            if ((e.getEventType() & DIRTY) != 0) dirty(e.getDisplayId());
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

    @Override public String see(int id) {
        Screen s = screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            // Something always moves in some apps, so it's the words that have to be still.
            settle(s, 500);
            Reading last = null;
            // Loaded means: it says something, and has stopped changing. Up to a limit, since some things never stop.
            long start = SystemClock.uptimeMillis(), changed = start;
            while (true) {
                Reading now = new Reading(elements(id));
                long at = SystemClock.uptimeMillis();
                if (last == null || now.getEmpty() || !steady(now).equals(steady(last))) changed = at;
                last = now;
                if (at - changed >= STILL_MS || at - start >= LOAD_MS) break;
                SystemClock.sleep(200);
            }
            s.reading = last;
            return last.getText() + last.getNote();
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
            return (app == null ? "" : "App: " + app + "\n") + new Reading(elements(0)).getText();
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
            byte[] all = new Reading(elements(id)).json(e -> s.keep(e.getNode())).getBytes(StandardCharsets.UTF_8);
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

    /** Whether nothing in the last reading was in words. */
    @Override public boolean wordless(int id) { return screen(id).reading.getWordless(); }

    /** Short-circuit on the first nonblack sample. Never consult a previous app's reading. */
    private static boolean hasPixels(Image image, int width, int height) {
        Image.Plane plane = image.getPlanes()[0];
        java.nio.ByteBuffer pixels = plane.getBuffer();
        for (int y = 0; y < 96; y++) {
            int row = (2 * y + 1) * height / 192 * plane.getRowStride();
            for (int x = 0; x < 64; x++) {
                int at = row + (2 * x + 1) * width / 128 * plane.getPixelStride();
                if (pixels.get(at) != 0 || pixels.get(at + 1) != 0 || pixels.get(at + 2) != 0) return true;
            }
        }
        return false;
    }

    @Override public String previewAvailability(int id) { return screen(id).preview; }

    @Override public String topApp(int id) {
        Screen s = screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            Transfer held = s.transfer;
            if (held != null) return held.pkg;
            String fallback = null;
            for (Object t : rootTasks(id)) {
                android.content.ComponentName c = (android.content.ComponentName) field(t, "topActivity");
                if (c == null) c = (android.content.ComponentName) field(t, "baseActivity");
                if (c == null) continue;
                if ((Boolean) field(t, "visible")) return c.getPackageName();
                if (fallback == null) fallback = c.getPackageName();
            }
            return fallback;
        } catch (Exception e) {
            return null;
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    private final Object ownership = new Object();

    private static final class Transfer {
        final int task;
        final String pkg;

        Transfer(int task, String pkg) { this.task = task; this.pkg = pkg; }

        String receipt(String status, boolean visible) {
            return "{\"taskId\":" + task + ",\"pkg\":" + org.json.JSONObject.quote(pkg)
                + ",\"status\":\"" + status + "\",\"visible\":" + visible + "}";
        }
    }

    /** An unrelated run must not pick up an owner's background window via takeBack or arrived. */
    private boolean reserved(String pkg) {
        synchronized (screens) {
            for (int i = 0; i < screens.size(); i++) {
                Transfer held = screens.valueAt(i).transfer;
                if (held != null && held.pkg.equals(pkg)) return true;
            }
            return false;
        }
    }

    private int location(int task) throws Exception {
        for (Object t : (List<?>) tasks.getClass().getMethod("getAllRootTaskInfos").invoke(tasks)) {
            if ((Integer) field(t, "taskId") == task) return (Integer) field(t, "displayId");
        }
        return -1;
    }

    private boolean inFront(int display, int task) throws Exception {
        if (display == 0) {
            Object focused = tasks.getClass().getMethod("getFocusedRootTaskInfo").invoke(tasks);
            return focused != null && (Integer) field(focused, "taskId") == task
                && (Integer) field(focused, "displayId") == 0 && (Boolean) field(focused, "visible")
                && field(focused, "topActivity") != null;
        }
        for (Object t : rootTasks(display)) {
            if ((Boolean) field(t, "visible") && field(t, "topActivity") != null)
                return (Integer) field(t, "displayId") == display && (Integer) field(t, "taskId") == task;
        }
        return false;
    }

    private boolean move(int task, int from, int to) throws Exception {
        int on = location(task);
        if (on == from) tasks.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class).invoke(tasks, task, to);
        else if (on != to) return false;
        if (to == 0) tasks.getClass().getMethod("setFocusedRootTask", int.class).invoke(tasks, task);
        for (int i = 0; i < 20; i++) {
            if (inFront(to, task)) return true;
            SystemClock.sleep(75);
        }
        return false;
    }

    @Override public String handoffToOwner(int id) {
        synchronized (ownership) {
            Screen s = screen(id);
            clearWatch(s, null);
            long me = Binder.clearCallingIdentity();
            try {
                if (s.transfer == null) {
                    for (Object t : rootTasks(id)) {
                        android.content.ComponentName top = (android.content.ComponentName) field(t, "topActivity");
                        if (top == null || !(Boolean) field(t, "visible")) continue;
                        s.transfer = new Transfer((Integer) field(t, "taskId"), top.getPackageName());
                        s.reading = new Reading(List.of());
                        break;
                    }
                }
                if (s.transfer != null) {
                    if (move(s.transfer.task, id, 0)) return s.transfer.receipt("onPhone", true);
                    if (location(s.transfer.task) == -1) return s.transfer.receipt("closed", false);
                }
            } catch (Exception e) {
                System.err.println("handoff: " + e);
            } finally {
                Binder.restoreCallingIdentity(me);
            }
            return (s.transfer == null ? new Transfer(-1, "") : s.transfer).receipt("failed", false);
        }
    }

    @Override public String reclaimFromOwner(int id, int expectedTaskId) {
        return restore(id, expectedTaskId, false);
    }

    @Override public String reopen(int id, int closedTaskId) {
        return restore(id, closedTaskId, true);
    }

    private String restore(int id, int expected, boolean reopen) {
        synchronized (ownership) {
            Screen s = screen(id);
            Transfer held = s.transfer;
            if (held == null || held.task != expected) return new Transfer(-1, "").receipt("mismatch", false);
            long me = Binder.clearCallingIdentity();
            try {
                if (location(expected) == -1) {
                    if (!reopen) return held.receipt("closed", false);
                    // Explicit fresh launch only. Never run arrived()'s package-based task search.
                    List<Integer> existing = new ArrayList<>();
                    for (Object t : (List<?>) tasks.getClass().getMethod("getAllRootTaskInfos").invoke(tasks)) {
                        existing.add((Integer) field(t, "taskId"));
                        // A singleTask launcher can reuse even a background window despite MULTIPLE_TASK.
                        android.content.ComponentName base = (android.content.ComponentName) field(t, "baseActivity");
                        if (base != null && held.pkg.equals(base.getPackageName())) return held.receipt("conflict", false);
                    }
                    exec(List.of("am", "start", "-W", "--display", "" + id, "-f", "0x18000000",
                        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", held.pkg), null, 15000);
                    for (Object t : rootTasks(id)) {
                        int fresh = (Integer) field(t, "taskId");
                        android.content.ComponentName top = (android.content.ComponentName) field(t, "topActivity");
                        if (!existing.contains(fresh) && top != null && held.pkg.equals(top.getPackageName()) && inFront(id, fresh)) {
                            trackTasks(s);
                            s.transfer = null;
                            return held.receipt("reopened", true);
                        }
                    }
                } else if (!reopen && move(expected, 0, id)) {
                    trackTasks(s);
                    s.transfer = null;
                    return held.receipt("returned", true);
                }
            } catch (Exception e) {
                System.err.println("restore: " + e);
            } finally {
                Binder.restoreCallingIdentity(me);
            }
            return held.receipt("failed", false);
        }
    }

    private static final long STILL_MS = 1_000, LOAD_MS = 8_000;

    /** What it says, whatever the numbers: a clock or a counter never stops. */
    private static String steady(Reading r) { return r.getText().replaceAll("\\d+", "0"); }

    /** What's in a display's windows, but never in Helm's own. */
    private List<El> elements(int display) throws Exception {
        List<El> out = new ArrayList<>();
        List<AccessibilityWindowInfo> ws = ui().getWindowsOnAllDisplays().get(display);
        if (ws != null) for (AccessibilityWindowInfo w : ws) {
            if (display == 0 && w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null || PKG.contentEquals(String.valueOf(root.getPackageName()))) continue;
            El all = El.of(root);
            // The root fills its window; the window's own bounds are only where it takes touches.
            out.addAll(all.shown(all.getAt()));
        }
        return out;
    }

    private static boolean offscreen(AccessibilityNodeInfo n) { return n.getExtras().getBoolean("AccessibilityNodeInfo.offscreen"); }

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

    /**
     * Waits until the picture has been still for a moment. A video or a spinner
     * never is, so a part that keeps changing doesn't count; only the most of it does.
     */
    private static void settle(Screen s, long maxMs) {
        long end = SystemClock.uptimeMillis() + maxMs;
        SystemClock.sleep(150);
        Rect all = new Rect(0, 0, s.width, s.height);
        Light was = null;
        for (int still = 0; SystemClock.uptimeMillis() < end; SystemClock.sleep(100)) {
            synchronized (s) {
                if (SystemClock.uptimeMillis() - s.lastFrameAt > 350) return;
                if (s.last == null) continue;
            }
            Light now = light(s, all);
            still = was == null || now.moved(was) ? 0 : still + 1;
            if (still == 3) return;
            was = now;
        }
    }

    // ---- acting ----

    private AccessibilityNodeInfo item(Screen s, int item) {
        List<El> items = s.reading.getItems();
        if (item < 1 || item > items.size()) throw new IllegalArgumentException("no item [" + item + "]; see the screen again");
        return items.get(item - 1).getNode();
    }

    /** Where an element is, once it's on the screen and has stopped moving: pages shift while they load. */
    private Rect steady(Screen s, AccessibilityNodeInfo n) {
        Rect last = null;
        int shown = 0;
        long end = SystemClock.uptimeMillis() + 5_000;
        while (true) {
            if (!n.refresh() || !n.isVisibleToUser()) throw new IllegalArgumentException("that's gone; see the screen again");
            if (offscreen(n) && shown++ < 3 && n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId())) {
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

    private Delivery touch(Screen s, AccessibilityNodeInfo n, long ms) throws Exception {
        Rect r = steady(s, n);
        return gesture(s.id, r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), ms);
    }

    /** Invokes Accessibility ACTION_CLICK / ACTION_LONG_CLICK on [n] or its nearest clickable ancestor. */
    private static boolean accessibilityClick(AccessibilityNodeInfo n, boolean hold) {
        int action = hold ? AccessibilityNodeInfo.ACTION_LONG_CLICK : AccessibilityNodeInfo.ACTION_CLICK;
        AccessibilityNodeInfo cur = n;
        for (int depth = 0; depth < 2 && cur != null; depth++) {
            if (!cur.refresh() || !cur.isEnabled() || !cur.isVisibleToUser()) return false;
            if (depth > 0 && (cur.isScrollable() || cur.getChildCount() != 1 || cur.getWindowId() != n.getWindowId())) return false;
            boolean listed = false;
            for (AccessibilityNodeInfo.AccessibilityAction a : cur.getActionList()) {
                if (a.getId() == action) { listed = true; break; }
            }
            if (listed || (hold ? cur.isLongClickable() : cur.isClickable())) return cur.performAction(action);
            cur = cur.getParent();
        }
        return false;
    }

    private boolean send(int display, InputEvent e, int mode) throws Exception {
        setDisplayId.invoke(e, display);
        return (Boolean) inject.invoke(input, e, mode);
    }

    private enum Delivery { REJECTED, ACCEPTED, UNCERTAIN }

    private Delivery gesture(int display, float x1, float y1, float x2, float y2, long ms) throws Exception {
        long down = SystemClock.uptimeMillis();
        int steps = (int) Math.max(1, ms / 12);
        boolean ok = true;
        for (int i = 0; i <= steps + 1; i++) {
            float k = Math.min(1f, (float) i / steps);
            int action = i == 0 ? MotionEvent.ACTION_DOWN : i > steps ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x1 + (x2 - x1) * k, y1 + (y2 - y1) * k, 0);
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try {
                // Async DOWN has no wait timeout to confuse with refusal to enqueue.
                // Wait for completion on UP, where failure can never trigger another click.
                boolean sent = send(display, e, i > steps ? 2 : 0);
                if (!sent && i == 0) return Delivery.REJECTED;
                ok &= sent;
            } catch (Exception uncertain) {
                return Delivery.UNCERTAIN;
            } finally {
                e.recycle();
            }
            if (i <= steps) SystemClock.sleep(ms / steps);
        }
        return ok ? Delivery.ACCEPTED : Delivery.UNCERTAIN;
    }

    private String activate(Screen s, AccessibilityNodeInfo n, boolean hold) throws Exception {
        Delivery result = touch(s, n, hold ? 700 : 40);
        if (result == Delivery.UNCERTAIN) return "uncertain";
        if (result == Delivery.REJECTED && !accessibilityClick(n, hold)) return "error: touch rejected";
        return "ok";
    }

    /** A drag that stops before letting go, so the content doesn't fly on past what hasn't been read. */
    private void pull(int display, float x1, float y1, float x2, float y2, long ms) throws Exception {
        long down = SystemClock.uptimeMillis();
        int moves = (int) Math.max(5, ms / 10), last = moves + 16;
        for (int i = 0; i <= last; i++) {
            float k = Math.min(1f, (float) i / moves);
            MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), i == 0 ? MotionEvent.ACTION_DOWN : i == last ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE,
                    x1 + (x2 - x1) * k + (i > moves ? (last - i) % 2 : 0), y1 + (y2 - y1) * k, 0);
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            send(display, e, i == last ? 2 : 0);
            e.recycle();
            SystemClock.sleep(10);
        }
    }

    @Override public String drag(int id, float x1, float y1, float x2, float y2, int ms) {
        Screen s = screen(id);
        return act(() -> {
            if (Math.min(x1, x2) < 0 || Math.min(y1, y2) < 0 || Math.max(x1, x2) >= s.width || Math.max(y1, y2) >= s.height) return "error: that's off the screen, which is " + s.width + " by " + s.height;
            pull(id, x1, y1, x2, y2, Math.max(50, Math.min(ms, 10_000)));
            settle(s, 1500);
            return "ok";
        });
    }

    /** Drags what's in an area along by about so many pixels, in as many goes as it takes. */
    private void pan(Screen s, Rect in, String way, float far) throws Exception {
        boolean across = way.equals("left") || way.equals("right");
        float room = (across ? in.width() : in.height()) * 0.8f;
        // An app takes a touch for a tap until it has gone this far, and doesn't count that part.
        float slop = 8f * s.dpi / 160 + 1;
        if (room < slop * 2) throw new IllegalArgumentException("it's too small to drag");
        if (far > (room - slop) * 10) throw new IllegalArgumentException("that's too far in one go");
        int sign = way.equals("down") || way.equals("right") ? 1 : -1;
        while (far > 0) {
            float by = Math.max(slop * 2, Math.min(room, far + slop)), half = sign * by / 2, x = in.exactCenterX(), y = in.exactCenterY();
            if (across) pull(s.id, x + half, y, x - half, y, 250);
            else pull(s.id, x, y + half, x, y - half, 250);
            far -= by - slop;
        }
    }

    private static Light light(Screen s, Rect in) {
        synchronized (s) {
            if (s.last == null) throw new IllegalArgumentException("nothing is drawn on the screen yet");
            Image.Plane p = s.last.getPlanes()[0];
            java.nio.ByteBuffer b = p.getBuffer();
            int row = p.getRowStride(), pixel = p.getPixelStride();
            return Light.of(new Box(in.left, in.top, in.right, in.bottom), (x, y) -> {
                int at = y * row + x * pixel;
                return (b.get(at) & 255) << 16 | (b.get(at + 1) & 255) << 8 | b.get(at + 2) & 255;
            });
        }
    }

    /** Scrolls, and says whether anything moved. Apps can't be asked: some say yes at the end, and some no before it. */
    private String scrolled(Screen s, Rect in, Go scroll) throws Exception {
        Light before = light(s, in);
        String words = before.isBlack() ? steady(new Reading(elements(s.id))) : null;
        scroll.run();
        settle(s, 1500);
        for (int wait : new int[]{0, 800}) {
            SystemClock.sleep(wait);
            if (words != null ? !steady(new Reading(elements(s.id))).equals(words) : light(s, in).moved(before)) return "ok";
        }
        return "end";
    }

    private interface Go { void run() throws Exception; }

    private String scroll(Screen s, AccessibilityNodeInfo n, String way, String far) throws Exception {
        if (!n.refresh()) return "error: that's gone; read the screen again";
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        if (!r.intersect(0, 0, s.width, s.height)) return "error: that's off the screen; scroll to it";
        if (!far.isEmpty()) {
            float px;
            try { px = Float.parseFloat(far); } catch (NumberFormatException e) { px = 0; }
            if (!(px > 0)) return "error: how far to scroll is a number of pixels, not " + far;
            float by = px;
            return scrolled(s, r, () -> { if (!atTop(n, way)) pan(s, r, way, by); });
        }
        // The app's own page turn where it has one: exact, and nothing is skipped.
        int page = way.equals("down") || way.equals("right") ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        return scrolled(s, r, () -> { if (!n.performAction(page) && !atTop(n, way)) pan(s, r, way, most(r, way)); });
    }

    /** Going up from the top: a drag there is a pull to refresh, which loads the page afresh and loses the place. */
    private static boolean atTop(AccessibilityNodeInfo n, String way) {
        if (!way.equals("up")) return false;
        n.refresh();
        List<AccessibilityNodeInfo.AccessibilityAction> can = n.getActionList();
        return !can.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD) && !can.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP);
    }

    /** A page, less some to keep the place by. */
    private static float most(Rect r, String way) { return (way.equals("left") || way.equals("right") ? r.width() : r.height()) * 0.65f; }

    @Override public String act(int id, int ref, String action, String arg) {
        Screen s = screen(id);
        return act(() -> {
            AccessibilityNodeInfo n = s.kept(ref);
            if (n == null) return "error: that element is from too long ago; read the screen again";
            switch (action) {
                case "tap": case "hold": {
                    String result = activate(s, n, action.equals("hold"));
                    if (!result.equals("ok")) return result;
                    break;
                }
                case "type": case "enter": {
                    String r = type(s, n, arg, action.equals("enter"));
                    if (r.startsWith("error")) return r;
                    break;
                }
                case "show": steady(s, n); break;
                case "down": case "up": case "left": case "right": return scroll(s, n, action, arg);
                default: {
                    if (action.equalsIgnoreCase("click") || action.equalsIgnoreCase("long_click")) {
                        if (accessibilityClick(n, action.equalsIgnoreCase("long_click"))) {
                            settle(s, 1500);
                            return "ok";
                        }
                        return "error: element didn't accept " + action;
                    }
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
        return act(() -> {
            if (x < 0 || y < 0 || x >= s.width || y >= s.height) return "error: that's off the screen";
            Delivery result = gesture(id, x, y, x, y, longPress ? 700 : 40);
            return result == Delivery.ACCEPTED ? "ok" : result == Delivery.REJECTED ? "error: touch rejected" : "uncertain";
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
        n.refresh();
        Box all = new Box(0, 0, s.width, s.height);
        El e = El.of(n);
        // Itself whatever it says, since it was asked for.
        El is = e.copyWith(e.getKids().stream().flatMap(k -> k.shown(all).stream()).toList());
        return new Reading(List.of()).describe(is, s.keep(n), 1);
    }

    @Override public String type(int id, String text, boolean enter) {
        Screen s = screen(id);
        return act(() -> type(s, null, text, enter));
    }

    private String type(Screen s, AccessibilityNodeInfo into, String text, boolean enter) throws Exception {
        int id = s.id;
        AccessibilityNodeInfo field = null;
        if (into != null) {
            String result = activate(s, into, false);
            if (!result.equals("ok")) return result;
            settle(s, 1500);
            field = into.refresh() && into.isEditable() ? into : null;
        }
        // e.g. a search box that opens a new page, which may still be on its way
        for (int i = 0; i < 12 && field == null; i++) {
            if (i > 0) SystemClock.sleep(250);
            field = focusedField(id);
        }
        if (field == null) return "error: no text field has the cursor; ui.keys(text) types into whatever does";
        String before = held(field);
        boolean ok = set(field, text) && took(field, text, before);
        if (!ok) {
            // Some only listen to keys. What's there goes first.
            String r = keys(id, text, () -> { press(id, "ctrl+a"); press(id, "backspace"); });
            if (r.startsWith("error")) return r;
            if (!took(field, text, before)) return "error: it didn't take the text";
        }
        if (enter) {
            SystemClock.sleep(150);
            if (!field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) press(id, "enter");
        }
        return "ok";
    }

    private static boolean set(AccessibilityNodeInfo field, String text) {
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    private static String held(AccessibilityNodeInfo f) { return f.isShowingHintText() || f.getText() == null ? "" : f.getText().toString(); }

    /** Whether a field holds what was typed, once it has had time to. One that's gone, or a password, can't be asked. */
    private static boolean took(AccessibilityNodeInfo field, String text, String before) {
        for (int i = 0; i < 10; i++) {
            if (!field.refresh() || field.isPassword() || Keys.took(text, before, held(field))) return true;
            SystemClock.sleep(100);
        }
        return false;
    }

    // Loaded when first needed: only the phone has it.
    private android.view.KeyCharacterMap keyboard;

    /** Types as a keyboard would, all of it or nothing. {@code first} is done once it's known that it can be. */
    private String keys(int display, String text, Go first) throws Exception {
        if (keyboard == null) keyboard = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD);
        StringBuilder cant = new StringBuilder();
        text.codePoints().distinct().forEach(c -> { if (keyboard.getEvents(Character.toChars(c)) == null) cant.appendCodePoint(c); });
        if (cant.length() > 0) return "error: can't type: " + cant + " (there are no keys for them, and the clipboard is the owner's)";
        first.run();
        if (text.isEmpty()) return "ok";
        for (android.view.KeyEvent e : keyboard.getEvents(text.toCharArray())) if (!press(display, e)) return "error: the app stopped taking keys; look at what was typed";
        return "ok";
    }

    private boolean press(int display, android.view.KeyEvent e) throws Exception {
        return send(display, android.view.KeyEvent.changeTimeRepeat(e, SystemClock.uptimeMillis(), 0), 2);
    }

    private boolean press(int display, String name) throws Exception {
        int[] k = Keys.parse(name);
        long now = SystemClock.uptimeMillis();
        boolean ok = true;
        for (int action : new int[] {android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP}) {
            ok &= press(display, new android.view.KeyEvent(now, now, action, k[0], 0, k[1], android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD));
        }
        return ok;
    }

    @Override public String keys(int id, String text) {
        Screen s = screen(id);
        return act(() -> {
            String r = keys(id, text, () -> {});
            settle(s, 1500);
            return r;
        });
    }

    @Override public String setText(int id, int ref, String text, String mode) {
        Screen s = screen(id);
        return act(() -> {
            AccessibilityNodeInfo f = s.kept(ref);
            if (f == null || !f.refresh() || !f.isEditable() || !f.isEnabled() || f.isPassword() || !f.isVisibleToUser()) return "unsupported";
            AccessibilityWindowInfo window = f.getWindow();
            if (window == null || window.getDisplayId() != id) return "unsupported";
            String value = ExactText.change(f.isShowingHintText() ? "" : f.getText(),
                    f.getTextSelectionStart(), f.getTextSelectionEnd(), text, mode);
            if (value == null || !set(f, value)) return "unsupported";
            settle(s, 1500);
            if (!f.refresh() || f.isPassword()) return "uncertain";
            return ExactText.verify(value, f.isShowingHintText() ? "" : f.getText());
        });
    }

    @Override public String paste(int id, String text, String html) {
        screen(id);
        return act(() -> {
            AccessibilityNodeInfo field = focus(id);
            if (field == null || field.isPassword()) return "error: focus a non-password field first";
            return ClipboardPaste.run(new ClipboardPaste.Port() {
                private final String pkg = ctx.getOpPackageName();
                private final Class<?> api = Class.forName("android.content.IClipboard");
                private final Object clipboard = service("clipboard", api.getName());

                public ClipData read() throws Exception {
                    return (ClipData) api.getMethod("getPrimaryClip", String.class, String.class, int.class, int.class)
                            .invoke(clipboard, pkg, null, 0, 0);
                }
                public void write(ClipData clip) throws Exception {
                    api.getMethod("setPrimaryClip", ClipData.class, String.class, String.class, int.class, int.class)
                            .invoke(clipboard, clip, pkg, null, 0, 0);
                }
                public void clear() throws Exception {
                    api.getMethod("clearPrimaryClip", String.class, String.class, int.class, int.class)
                            .invoke(clipboard, pkg, null, 0, 0);
                }
                public boolean paste() throws Exception {
                    if (!field.refresh() || !field.isFocused() || field.isPassword() || !field.equals(focus(id))) return false;
                    if (field.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true;
                    return field.equals(focus(id)) && press(id, "ctrl+v");
                }
                public void waitForReader() { SystemClock.sleep(200); }
                public void pauseForVerify() { SystemClock.sleep(25); }
            }, text, html);
        });
    }

    private AccessibilityNodeInfo focusedField(int display) throws Exception {
        AccessibilityNodeInfo f = focus(display);
        return f != null && f.isEditable() ? f : null;
    }

    private AccessibilityNodeInfo focus(int display) throws Exception {
        List<AccessibilityWindowInfo> ws = ui().getWindowsOnAllDisplays().get(display);
        if (ws == null) return null;
        for (AccessibilityWindowInfo w : ws) {
            AccessibilityNodeInfo root = w.getRoot();
            AccessibilityNodeInfo f = root == null ? null : root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (f != null) return f;
        }
        return null;
    }

    @Override public String scroll(int id, String way) {
        Screen s = screen(id);
        return act(() -> {
            if (!List.of("up", "down", "left", "right").contains(way)) return "error: scroll up, down, left or right, not " + way;
            Rect r = new Rect(0, s.height / 6, s.width, s.height * 5 / 6);
            return scrolled(s, r, () -> pan(s, r, way, most(r, way)));
        });
    }

    @Override public String key(int id, String name) {
        Screen s = screen(id);
        return act(() -> {
            if (!press(id, name)) return "error: nothing on the screen took the key";
            settle(s, 1500);
            return "ok";
        });
    }

    @Override public void touch(int id, MotionEvent e) {
        Screen s = screen(id);
        if (s.transfer != null || !s.preview.equals("Visible")) return;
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
            if (f == null || f.isPassword() || f.isAccessibilityDataSensitive()) return null;
            return f.isShowingHintText() || f.getText() == null ? "" : f.getText().toString();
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

    /** The same commands by their full names, or raw input device injection around {@link #guard}. */
    private static final java.util.regex.Pattern AROUND =
            java.util.regex.Pattern.compile("/(system|apex|vendor)/\\S*bin/(input|am|cmd|screencap|screenrecord|uiautomator|monkey|app_process)\\b|\\bservice\\s+call\\s+(input|activity|window)|/dev/input|\\bsendevent\\b");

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

    @Override public ParcelFileDescriptor contentOp(String op, String requestJson) {
        checkCaller();
        long me = Binder.clearCallingIdentity();
        try {
            String result = ContentBridge.run(ctx.getAttributionSource(), op, requestJson);
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            Thread t = new Thread(() -> {
                try (java.io.OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    out.write(result.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (Exception ignored) {}
            });
            t.start();
            return pipe[0];
        } catch (Exception e) {
            throw new IllegalStateException(e.toString());
        } finally {
            Binder.restoreCallingIdentity(me);
        }
    }

    @Override public String publishFile(String path, ParcelFileDescriptor data, long bytes, boolean overwrite) {
        checkCaller();
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(data)) {
            Publish.save(path, in, bytes, overwrite);
            return "ok";
        } catch (java.nio.file.FileAlreadyExistsException e) {
            return "error: file already exists";
        } catch (Exception e) {
            return "error: couldn't publish download";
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
        File[] procs = new File("/proc").listFiles((d, n) -> n.matches("\\d+"));
        if (procs == null) return;
        for (File d : procs) {
            int pid = Integer.parseInt(d.getName());
            if (run.equals(runOf(pid))) android.os.Process.killProcess(pid);
        }
    }

    /** Whether a run started this process, or one it comes from: it may have dropped the variable since. */
    @Override public boolean fromRun(int pid) {
        checkCaller();
        for (int p = pid; p > 1 && p != android.os.Process.myPid(); p = parent(p)) if (runOf(p) != null) return true;
        return false;
    }

    /** The run a process has in its variables, or null. */
    private static String runOf(int pid) {
        try (FileInputStream in = new FileInputStream("/proc/" + pid + "/environ")) {
            for (String v : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\0")) if (v.startsWith("HELM_RUN=")) return v.substring(9);
        } catch (Exception ignored) {} // not ours to read, or gone
        return null;
    }

    private static int parent(int pid) {
        try (FileInputStream in = new FileInputStream("/proc/" + pid + "/stat")) {
            String s = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return Integer.parseInt(s.substring(s.lastIndexOf(')') + 2).split(" ")[1]); // the name before it can hold anything
        } catch (Exception e) {
            return 0;
        }
    }

    @Override public void quit() {
        checkCaller();
        releaseAll();
        System.exit(0);
    }

    private static String clip(String s, int max) { return s.length() <= max ? s : s.substring(0, max) + "…"; }
}
