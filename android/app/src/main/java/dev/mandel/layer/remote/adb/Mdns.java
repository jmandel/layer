package dev.mandel.layer.remote.adb;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Discovers Wireless Debugging mDNS ports (_adb-tls-pairing and _adb-tls-connect).
 *
 * Security & lifecycle invariants:
 * - Always connects on 127.0.0.1 (caller never dials discovered LAN hosts).
 * - When localOnly is requested, prefers advertisements whose resolved IP matches a local
 *   network interface on this phone and rejects confirmed foreign LAN hosts.
 * - Uses monotonic System.nanoTime() deadlines and cleans up NsdManager listeners even if
 *   onDiscoveryStarted fires after cancellation/timeout.
 */
public final class Mdns {
    private static final String TAG = "LayerMdns";
    public static final String PAIRING = "_adb-tls-pairing._tcp", CONNECT = "_adb-tls-connect._tcp";
    public static final String PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK";

    private Mdns() {}

    /**
     * Android 17+ enforces ACCESS_LOCAL_NETWORK for apps targeting SDK 37+.
     * Older-targeting apps (e.g. targetSdk 35) retain implicit local-network access unless
     * explicitly restricted by the platform, in which case startDiscovery raises a runtime
     * SecurityException or discovery error that we still translate cleanly.
     */
    public static boolean needsLocalNetworkPermission(Context c) {
        int targetSdk = 0;
        try {
            targetSdk = c.getApplicationInfo().targetSdkVersion;
        } catch (RuntimeException ignored) {}
        if (Build.VERSION.SDK_INT < 37 || targetSdk < 37) return false;
        boolean defined;
        try {
            c.getPackageManager().getPermissionInfo(PERMISSION_ACCESS_LOCAL_NETWORK, 0);
            defined = true;
        } catch (PackageManager.NameNotFoundException e) {
            defined = false;
        } catch (RuntimeException e) {
            defined = false;
        }
        boolean granted = defined &&
            c.checkSelfPermission(PERMISSION_ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED;
        return needsLocalNetworkPermission(Build.VERSION.SDK_INT, targetSdk, defined, granted);
    }

    /** Pure predicate tested directly on the JVM (legacy 3-arg signature assumes targetSdk == sdkInt). */
    public static boolean needsLocalNetworkPermission(int sdkInt, boolean permissionDefined, boolean granted) {
        return sdkInt >= 36 && permissionDefined && !granted;
    }

    /** Pure target-SDK-aware predicate tested directly on the JVM. */
    public static boolean needsLocalNetworkPermission(int sdkInt, int targetSdk, boolean permissionDefined, boolean granted) {
        return sdkInt >= 37 && targetSdk >= 37 && permissionDefined && !granted;
    }

    public static IOException discoveryFailure(String type, int errorCode, boolean localNetworkDenied) {
        if (localNetworkDenied) {
            return new IOException(
                "Local network permission is required to find Wireless debugging automatically, or enter the port manually."
            );
        }
        if (errorCode >= 0) {
            return new IOException(
                "Could not scan for Wireless debugging (mDNS error " + errorCode + "). " +
                    "Check Wi-Fi and Local network permission, or enter the port manually."
            );
        }
        return new IOException(
            "Could not scan for Wireless debugging. Check Wi-Fi and Local network permission, or enter the port manually."
        );
    }

    public static IOException resolveFailure(int errorCode) {
        return new IOException(
            "Found Wireless debugging but could not read its port (error " + errorCode + "). " +
                "Keep the pairing dialog open, or enter the port manually."
        );
    }

    /** Collects normalized IP addresses currently bound to this device's network interfaces. */
    public static Set<String> localInterfaceAddresses() {
        Set<String> out = new HashSet<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return out;
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    String norm = normalizeAddress(addrs.nextElement().getHostAddress());
                    if (norm != null) out.add(norm);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "localInterfaceAddresses failed", e);
        }
        return out;
    }

    static String normalizeAddress(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        int pct = s.indexOf('%');
        if (pct >= 0) s = s.substring(0, pct);
        return s.toLowerCase();
    }

    static boolean isLocalHost(String hostAddress, Set<String> localAddresses) {
        String norm = normalizeAddress(hostAddress);
        if (norm == null) return false;
        if ("127.0.0.1".equals(norm) || "::1".equals(norm)) return true;
        return localAddresses.contains(norm);
    }

    interface DiscoveryCallbacks<S> {
        void onDiscoveryStarted();
        void onServiceFound(S service);
        void onStartDiscoveryFailed(int errorCode);
    }

    interface ResolveResult {
        int port();
        Integer errorCode();
        default String hostAddress() { return null; }
    }

    interface Backend<S> {
        void startDiscovery(String type, DiscoveryCallbacks<S> callbacks) throws IOException;
        void stopDiscovery();
        ResolveResult resolve(S service, long timeoutMs) throws InterruptedException;
    }

    private static final class StartError {
        final int code;
        StartError(int code) { this.code = code; }
    }

    /** Ports found within timeoutMs. Blocks; call off the main thread. Fails fast on mDNS/permission errors. */
    public static List<Integer> ports(Context c, String type, long timeoutMs) throws InterruptedException, IOException {
        return ports(c, type, timeoutMs, true);
    }

    /**
     * Ports found within timeoutMs. When [localOnly] is true, advertisements whose resolved IP
     * belongs to another device on the LAN are skipped and this phone's own addresses come first.
     */
    public static List<Integer> ports(Context c, String type, long timeoutMs, boolean localOnly)
            throws InterruptedException, IOException {
        if (needsLocalNetworkPermission(c)) {
            Log.w(TAG, "ACCESS_LOCAL_NETWORK not granted for " + type);
            throw discoveryFailure(type, -1, true);
        }
        NsdManager nsd = c.getSystemService(NsdManager.class);
        if (nsd == null) {
            throw new IOException("Network service discovery is unavailable on this device. Enter the port manually.");
        }
        AndroidBackend backend = new AndroidBackend(nsd);
        Set<String> localAddrs = localInterfaceAddresses();
        try {
            return collectPorts(backend, type, timeoutMs, () -> needsLocalNetworkPermission(c), localAddrs, localOnly);
        } catch (SecurityException e) {
            Log.w(TAG, "discoverServices rejected by platform security check for " + type, e);
            throw discoveryFailure(type, -1, true);
        }
    }

    /**
     * Starts a lightweight live mDNS observer for [CONNECT] while the Remote Agent Access screen
     * is visible, invoking [onLocalPort] whenever a local Wireless debugging port resolves.
     * Caller MUST close the returned handle in onStop().
     */
    public interface PortCallback {
        void onLocalPort(int port);
    }

    public static AutoCloseable watchConnect(Context c, PortCallback callback) {
        if (needsLocalNetworkPermission(c)) return () -> {};
        NsdManager nsd = c.getSystemService(NsdManager.class);
        if (nsd == null) return () -> {};

        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicBoolean started = new AtomicBoolean(false);
        AtomicBoolean stopped = new AtomicBoolean(false);
        Set<Integer> seenPorts = Collections.synchronizedSet(new HashSet<>());

        final NsdManager.DiscoveryListener[] holder = new NsdManager.DiscoveryListener[1];
        Runnable stopOnce = () -> {
            if (started.get() && stopped.compareAndSet(false, true)) {
                NsdManager.DiscoveryListener l = holder[0];
                if (l != null) {
                    try { nsd.stopServiceDiscovery(l); } catch (RuntimeException ignored) {}
                }
            }
        };

        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String regType) {
                started.set(true);
                if (closed.get()) stopOnce.run();
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (closed.get()) return;
                try {
                    @SuppressWarnings("deprecation")
                    NsdManager.ResolveListener rl = new NsdManager.ResolveListener() {
                        @Override public void onResolveFailed(NsdServiceInfo i, int e) {}

                        @Override
                        public void onServiceResolved(NsdServiceInfo info) {
                            if (closed.get()) return;
                            int port = info.getPort();
                            if (port <= 0 || port > 65535) return;
                            InetAddress host = info.getHost();
                            String hostAddr = host != null ? host.getHostAddress() : null;
                            Set<String> localAddrs = localInterfaceAddresses();
                            // Reject confirmed foreign LAN hosts.
                            if (hostAddr != null && !localAddrs.isEmpty() && !isLocalHost(hostAddr, localAddrs)) {
                                Log.d(TAG, "watchConnect ignoring foreign host " + hostAddr + ":" + port);
                                return;
                            }
                            if (seenPorts.add(port)) {
                                callback.onLocalPort(port);
                            }
                        }
                    };
                    nsd.resolveService(serviceInfo, rl);
                } catch (RuntimeException e) {
                    Log.w(TAG, "watchConnect resolve failed", e);
                }
            }

            @Override public void onServiceLost(NsdServiceInfo serviceInfo) {}
            @Override public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "watchConnect onStartDiscoveryFailed error=" + errorCode);
            }

            @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
        };
        holder[0] = listener;

        try {
            nsd.discoverServices(CONNECT, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException e) {
            Log.w(TAG, "watchConnect discoverServices failed", e);
            return () -> {};
        }

        return () -> {
            closed.set(true);
            stopOnce.run();
        };
    }

    interface BoolSupplier {
        boolean getAsBoolean();
    }

    static <S> List<Integer> collectPorts(
        Backend<S> backend,
        String type,
        long timeoutMs,
        BoolSupplier localNetworkDenied
    ) throws InterruptedException, IOException {
        return collectPorts(backend, type, timeoutMs, localNetworkDenied, Collections.emptySet(), false);
    }

    static <S> List<Integer> collectPorts(
        Backend<S> backend,
        String type,
        long timeoutMs,
        BoolSupplier localNetworkDenied,
        Set<String> localAddresses,
        boolean localOnly
    ) throws InterruptedException, IOException {
        LinkedBlockingQueue<Object> events = new LinkedBlockingQueue<>();
        AtomicBoolean started = new AtomicBoolean(false);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean stopped = new AtomicBoolean(false);

        Runnable stopOnce = () -> {
            if (started.get() && stopped.compareAndSet(false, true)) {
                try { backend.stopDiscovery(); } catch (RuntimeException ignored) {}
            }
        };

        DiscoveryCallbacks<S> callbacks = new DiscoveryCallbacks<S>() {
            @Override
            public void onDiscoveryStarted() {
                started.set(true);
                if (cancelled.get()) {
                    // Timeout or exception occurred before onDiscoveryStarted arrived: clean up now.
                    stopOnce.run();
                }
            }

            @Override
            public void onServiceFound(S service) {
                if (!cancelled.get()) events.add(service);
            }

            @Override
            public void onStartDiscoveryFailed(int errorCode) {
                Log.w(TAG, "onStartDiscoveryFailed type=" + type + " error=" + errorCode);
                events.add(new StartError(errorCode));
            }
        };

        try {
            backend.startDiscovery(type, callbacks);
        } catch (SecurityException e) {
            Log.w(TAG, "startDiscovery threw SecurityException for " + type, e);
            throw discoveryFailure(type, -1, true);
        }

        Set<Integer> localPorts = new LinkedHashSet<>();
        Set<Integer> unknownHostPorts = new LinkedHashSet<>();
        Set<Integer> foreignPorts = new LinkedHashSet<>();
        Integer lastResolveError = null;
        long endNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        try {
            while (true) {
                long remNanos = endNanos - System.nanoTime();
                if (remNanos <= 0L) break;
                Object ev = events.poll(remNanos, TimeUnit.NANOSECONDS);
                if (ev == null) break;
                if (ev instanceof StartError) {
                    StartError err = (StartError) ev;
                    throw discoveryFailure(type, err.code, localNetworkDenied.getAsBoolean());
                }
                @SuppressWarnings("unchecked")
                S service = (S) ev;
                long resolveMs = Math.max(500L, TimeUnit.NANOSECONDS.toMillis(Math.max(0L, endNanos - System.nanoTime())));
                ResolveResult res = backend.resolve(service, resolveMs);
                if (res.port() > 0) {
                    String hostAddr = res.hostAddress();
                    if (hostAddr == null || hostAddr.isEmpty()) {
                        unknownHostPorts.add(res.port());
                        // Shorten remaining wait once we have a candidate.
                        long capNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(700L);
                        if (capNanos < endNanos) endNanos = capNanos;
                    } else if (isLocalHost(hostAddr, localAddresses)) {
                        localPorts.add(res.port());
                        long capNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400L);
                        if (capNanos < endNanos) endNanos = capNanos;
                    } else {
                        foreignPorts.add(res.port());
                    }
                } else if (res.errorCode() != null) {
                    lastResolveError = res.errorCode();
                }
            }
        } finally {
            cancelled.set(true);
            stopOnce.run();
        }

        LinkedHashSet<Integer> ordered = new LinkedHashSet<>(localPorts);
        ordered.addAll(unknownHostPorts);
        if (!localOnly || localAddresses.isEmpty()) {
            ordered.addAll(foreignPorts);
        }
        if (ordered.isEmpty() && lastResolveError != null) {
            throw resolveFailure(lastResolveError);
        }
        return new ArrayList<>(ordered);
    }

    private static final class AndroidBackend implements Backend<NsdServiceInfo> {
        private final NsdManager nsd;
        private NsdManager.DiscoveryListener listener;

        AndroidBackend(NsdManager nsd) {
            this.nsd = nsd;
        }

        @Override
        public void startDiscovery(String type, DiscoveryCallbacks<NsdServiceInfo> callbacks) throws IOException {
            listener = new NsdManager.DiscoveryListener() {
                @Override public void onServiceFound(NsdServiceInfo s) { callbacks.onServiceFound(s); }
                @Override public void onServiceLost(NsdServiceInfo s) {}
                @Override public void onDiscoveryStarted(String t) { callbacks.onDiscoveryStarted(); }
                @Override public void onDiscoveryStopped(String t) {}
                @Override public void onStartDiscoveryFailed(String t, int e) { callbacks.onStartDiscoveryFailed(e); }
                @Override public void onStopDiscoveryFailed(String t, int e) {
                    Log.w(TAG, "onStopDiscoveryFailed type=" + t + " error=" + e);
                }
            };
            try {
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "discoverServices illegal argument for " + type, e);
                throw discoveryFailure(type, -1, false);
            }
        }

        @Override
        public void stopDiscovery() {
            if (listener != null) {
                nsd.stopServiceDiscovery(listener);
            }
        }

        @Override
        @SuppressWarnings("deprecation")
        public ResolveResult resolve(NsdServiceInfo s, long timeoutMs) throws InterruptedException {
            LinkedBlockingQueue<ResolveResult> result = new LinkedBlockingQueue<>();
            try {
                nsd.resolveService(s, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo i, int e) {
                        Log.w(TAG, "onResolveFailed service=" + (i != null ? i.getServiceName() : "?") + " error=" + e);
                        result.add(resolved(-1, e, null));
                    }
                    @Override public void onServiceResolved(NsdServiceInfo i) {
                        InetAddress host = i.getHost();
                        result.add(resolved(i.getPort(), null, host != null ? host.getHostAddress() : null));
                    }
                });
            } catch (RuntimeException e) {
                Log.w(TAG, "resolveService threw", e);
                return resolved(-1, -1, null);
            }
            ResolveResult r = result.poll(timeoutMs, TimeUnit.MILLISECONDS);
            return r == null ? resolved(-1, null, null) : r;
        }

        private static ResolveResult resolved(int port, Integer errorCode, String hostAddr) {
            return new ResolveResult() {
                @Override public int port() { return port; }
                @Override public Integer errorCode() { return errorCode; }
                @Override public String hostAddress() { return hostAddr; }
            };
        }
    }
}
