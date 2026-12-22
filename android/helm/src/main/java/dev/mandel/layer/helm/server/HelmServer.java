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
    public static final int VERSION = 6;
    public static final int PORT = 28417;
    static final String PKG = "dev.mandel.layer.helm";
    static final String AUTHORITY = PKG + ".server";

    // DisplayManager flags: public, presentation, own content only, touch, rotates with content,
    // trusted, own display group, always unlocked, own focus. Without "destroy content on
    // removal", apps move to the back of the main display when the screen closes.
    private static final int FLAGS = 1 | 2 | 8 | 1 << 6 | 1 << 7 | 1 << 10 | 1 << 11 | 1 << 12 | 1 << 14;
    private static final int FLAGS_BASIC = 1 | 2 | 8 | 1 << 6 | 1 << 7 | 1 << 10;

    private static final int IME_FALLBACK = 1; // keyboard on the owner's screen, typing here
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
        final List<Integer> taskIds = new ArrayList<>();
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

    @Override public String open(int id, String component, String uri) {
        Screen s = screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            String pkg = component == null ? null : component.substring(0, component.indexOf('/'));
            if (PKG.equals(pkg)) return "error: that's Helm itself";
            if (pkg != null && pkg.equals(ownerApp())) return "error: the owner is using that app right now; do something else or ask";
            List<String> cmd = new ArrayList<>(List.of("am", "start", "-W", "--display", "" + id));
            if (component != null) cmd.addAll(List.of("-n", component));
            if (uri != null) cmd.addAll(List.of("-a", "android.intent.action.VIEW", "-d", uri));
            else cmd.addAll(List.of("-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER"));
            String out = exec(cmd, null, 15_000);
            if (out.contains("Error") || out.contains("Exception")) return "error: " + clip(out, 400);
            drawn(s);
            settle(s, 4000);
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
                | android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        u.setServiceInfo(i);
        SystemClock.sleep(500);
        ui = u;
        return u;
    }

    @Override public String see(int id) {
        Screen s = screen(id);
        long me = Binder.clearCallingIdentity();
        try {
            settle(s, 1500);
            List<AccessibilityNodeInfo> items = new ArrayList<>();
            long start = SystemClock.uptimeMillis(), changed = start;
            String text = "";
            boolean loading;
            // A page that's still loading can look finished: nothing moves, and only its frame is there. So wait
            // until what it says has stopped changing, and give one that says little, or shows a spinner, longer.
            while (true) {
                List<AccessibilityNodeInfo> found = new ArrayList<>();
                busy = web = false;
                String now = read(id, found);
                long at = SystemClock.uptimeMillis();
                if (!now.equals(text)) changed = at;
                text = now;
                items = found;
                loading = busy;
                boolean thin = text.isEmpty() || (web && text.length() < THIN);
                if (at - changed >= 500 && at - start >= (loading ? 6_000 : thin ? 4_000 : 500) || at - start >= 8_000) break;
                SystemClock.sleep(200);
            }
            s.items = items;
            return text.isEmpty() ? "(nothing readable; use look)" : loading ? text + "\n(something is still loading)" : text;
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

    private String read(int display, List<AccessibilityNodeInfo> items) throws Exception {
        List<AccessibilityWindowInfo> ws = ui().getWindowsOnAllDisplays().get(display);
        StringBuilder out = new StringBuilder(), below = new StringBuilder();
        if (ws == null) return "";
        for (AccessibilityWindowInfo w : ws) {
            if (display == 0 && w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null || PKG.contentEquals(String.valueOf(root.getPackageName()))) continue;
            walk(root, items, out, below);
        }
        if (out.length() > ON_MAX) return out.substring(0, ON_MAX) + "\n(more; scroll)";
        if (below.length() == 0) return out.toString();
        String more = below.length() > BELOW_MAX ? below.substring(0, below.lastIndexOf("\n", BELOW_MAX)) + "\n(and more)" : below.toString().trim();
        return out + "\nFurther down the page, not on your screen yet (tapping one scrolls to it):\n" + more;
    }

    /** What the last reading came across: a spinner, and a web page. */
    private boolean busy, web;
    private static final int THIN = 900;

    private void note(AccessibilityNodeInfo n) {
        String c = String.valueOf(n.getClassName());
        if (c.equals("android.webkit.WebView")) web = true;
        // Chrome before it has passed on what's in the page.
        if (n.getChildCount() == 0 && "Web View".contentEquals(String.valueOf(label(n)))) busy = true;
        if (!c.equals("android.widget.ProgressBar")) return;
        AccessibilityNodeInfo.RangeInfo r = n.getRangeInfo();
        if (r == null || (r.getCurrent() > r.getMin() && r.getCurrent() < r.getMax())) busy = true;
    }

    private static final int ON_MAX = 14_000, BELOW_MAX = 4_000;

    /** Web pages list everything in them. 0: on the screen; -1: scrolled past; 1: further down. */
    private static int place(AccessibilityNodeInfo n) {
        Bundle x = n.getExtras();
        if (!x.getBoolean("AccessibilityNodeInfo.offscreen")) return 0;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        return x.getInt("AccessibilityNodeInfo.unclippedBottom", r.bottom) <= r.top ? -1 : 1;
    }

    /** Scrolls an item of a web page into view, if it isn't. */
    private void show(Screen s, int item) {
        if (item < 1 || item > s.items.size()) return;
        AccessibilityNodeInfo n = s.items.get(item - 1);
        if (n.refresh() && place(n) != 0 && n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId())) settle(s, 2000);
    }

    private static CharSequence label(AccessibilityNodeInfo n) {
        if (n.getText() != null && n.getText().length() > 0) return n.getText();
        if (n.getContentDescription() != null && n.getContentDescription().length() > 0) return n.getContentDescription();
        return null;
    }

    private static void gather(AccessibilityNodeInfo n, StringBuilder into) {
        for (int i = 0; i < n.getChildCount() && into.length() < 200; i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null || !c.isVisibleToUser() || c.isClickable() || c.isEditable()) continue;
            CharSequence l = label(c);
            if (l != null) into.append(into.length() > 0 ? " · " : "").append(l);
            else gather(c, into);
        }
    }

    private static boolean hasControls(AccessibilityNodeInfo n) {
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null && c.isVisibleToUser() && (c.isClickable() || c.isEditable() || c.isScrollable() || hasControls(c))) return true;
        }
        return false;
    }

    private void walk(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> items, StringBuilder on, StringBuilder below) {
        if (n == null || !n.isVisibleToUser()) return;
        note(n);
        int place = place(n);
        if (place < 0 && n.getChildCount() == 0) return;
        StringBuilder out = place == 0 ? on : below;
        CharSequence own = label(n);
        boolean control = n.isClickable() || n.isEditable() || n.isCheckable() || n.isLongClickable();
        boolean deeper = true;
        if (place >= 0 && (control || n.isScrollable())) {
            StringBuilder l = new StringBuilder(own == null ? "" : own);
            if (own == null && control) gather(n, l);
            items.add(n);
            String kind = n.isEditable() ? "field" : n.isCheckable() ? (n.isChecked() ? "on" : "off") : control ? "button" : "list";
            out.append('[').append(items.size()).append("] ").append(kind);
            if (n.isEditable() && n.isPassword()) out.append(" (password)");
            else if (n.isEditable() && n.isShowingHintText()) out.append(" (empty) hint: ").append(clip(l.toString(), 80));
            else if (l.length() > 0) out.append(' ').append(clip(l.toString().replace('\n', ' '), 220));
            else if (n.getViewIdResourceName() != null) out.append(" id:").append(n.getViewIdResourceName().replaceAll(".*/", ""));
            if (n.isSelected()) out.append(" (selected)");
            if (n.isFocused()) out.append(" (focused)");
            if (!n.isEnabled()) out.append(" (disabled)");
            out.append('\n');
            deeper = !control || hasControls(n);
        } else if (own != null && place >= 0) {
            out.append(clip(own.toString().replace('\n', ' '), 600)).append('\n');
        }
        if (!deeper) return;
        for (int i = 0; i < n.getChildCount() && on.length() < ON_MAX + 1_000 && below.length() < BELOW_MAX + 1_000; i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            // Texts already folded into an unlabelled control above aren't repeated.
            if (control && own == null && c != null && !c.isClickable() && !c.isEditable() && !hasControls(c)) continue;
            walk(c, items, on, below);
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

    private Rect find(Screen s, int item) {
        if (item < 1 || item > s.items.size()) throw new IllegalArgumentException("no item [" + item + "]; see the screen again");
        AccessibilityNodeInfo n = s.items.get(item - 1);
        if (!n.refresh() || !n.isVisibleToUser()) throw new IllegalArgumentException("[" + item + "] is gone; see the screen again");
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        if (!r.intersect(0, 0, s.width, s.height)) throw new IllegalArgumentException("[" + item + "] is off screen; scroll to it");
        return r;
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

    private interface Act { String run() throws Exception; }

    private String act(Screen s, Act a) {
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

    /** Whether something else, like a bar along the bottom, lies over the middle of an item. */
    private boolean covered(Screen s, int item, Rect r) {
        Rect o = new Rect();
        for (int i = 0; i < s.items.size(); i++) {
            if (i == item - 1) continue;
            s.items.get(i).getBoundsInScreen(o);
            // One inside the other is a part of it, or what it's part of.
            if (o.contains(r.centerX(), r.centerY()) && !o.contains(r) && !r.contains(o)) return true;
        }
        return false;
    }

    @Override public String tap(int id, int item, boolean longPress) {
        Screen s = screen(id);
        return act(s, () -> {
            show(s, item);
            Rect r = find(s, item);
            if (covered(s, item, r)) {
                AccessibilityNodeInfo n = s.items.get(item - 1);
                if (n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId())) {
                    settle(s, 1500);
                    r = find(s, item);
                }
                // Still under it: press the control itself, wherever it is.
                if (covered(s, item, r) && n.performAction(longPress ? AccessibilityNodeInfo.ACTION_LONG_CLICK : AccessibilityNodeInfo.ACTION_CLICK)) return "ok";
            }
            gesture(id, r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), longPress ? 700 : 40);
            return "ok";
        });
    }

    @Override public String type(int id, int item, String text, boolean enter) {
        Screen s = screen(id);
        return act(s, () -> {
            AccessibilityNodeInfo field = null;
            if (item > 0) {
                show(s, item);
                Rect r = find(s, item);
                gesture(id, r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), 40);
                settle(s, 1500);
                field = s.items.get(item - 1);
                if (!field.refresh() || !field.isEditable()) field = null;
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
        });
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
            Rect r = item > 0 ? find(s, item) : new Rect(0, s.height / 6, s.width, s.height * 5 / 6);
            float cx = r.exactCenterX(), cy = r.exactCenterY(), dx = r.width() * 0.35f, dy = r.height() * 0.35f;
            switch (direction) {
                case "up": gesture(id, cx, cy - dy, cx, cy + dy, 260); break;
                case "left": gesture(id, cx - dx, cy, cx + dx, cy, 260); break;
                case "right": gesture(id, cx + dx, cy, cx - dx, cy, 260); break;
                default: gesture(id, cx, cy + dy, cx, cy - dy, 260);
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

    @Override public void setDriving(int id, boolean driving) {
        screen(id);
        long me = Binder.clearCallingIdentity();
        try { imePolicy(id, driving ? IME_FALLBACK : IME_HIDE); } finally { Binder.restoreCallingIdentity(me); }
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
