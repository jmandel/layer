package dev.mandel.layer.remote.adb;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Discovers Wireless Debugging mDNS ports (_adb-tls-pairing and _adb-tls-connect).
 */
public final class Mdns {
    private static final String TAG = "LayerMdns";
    public static final String PAIRING = "_adb-tls-pairing._tcp", CONNECT = "_adb-tls-connect._tcp";
    public static final String PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK";

    private Mdns() {}

    /**
     * Android 17+ guards local-network / mDNS discovery with a runtime permission.
     * Returns true only when the platform defines the permission and it is not yet granted.
     */
    public static boolean needsLocalNetworkPermission(Context c) {
        if (Build.VERSION.SDK_INT < 36) return false;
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
        return needsLocalNetworkPermission(Build.VERSION.SDK_INT, defined, granted);
    }

    /** Pure predicate tested directly on the JVM. */
    public static boolean needsLocalNetworkPermission(int sdkInt, boolean permissionDefined, boolean granted) {
        return sdkInt >= 36 && permissionDefined && !granted;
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

    interface DiscoveryCallbacks<S> {
        void onDiscoveryStarted();
        void onServiceFound(S service);
        void onStartDiscoveryFailed(int errorCode);
    }

    interface ResolveResult {
        int port();
        Integer errorCode();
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
        if (needsLocalNetworkPermission(c)) {
            Log.w(TAG, "ACCESS_LOCAL_NETWORK not granted for " + type);
            throw discoveryFailure(type, -1, true);
        }
        NsdManager nsd = c.getSystemService(NsdManager.class);
        if (nsd == null) {
            throw new IOException("Network service discovery is unavailable on this device. Enter the port manually.");
        }
        AndroidBackend backend = new AndroidBackend(nsd);
        try {
            return collectPorts(backend, type, timeoutMs, () -> needsLocalNetworkPermission(c));
        } catch (SecurityException e) {
            Log.w(TAG, "discoverServices rejected by platform security check for " + type, e);
            throw discoveryFailure(type, -1, true);
        }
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
        LinkedBlockingQueue<Object> events = new LinkedBlockingQueue<>();
        AtomicBoolean started = new AtomicBoolean(false);
        DiscoveryCallbacks<S> callbacks = new DiscoveryCallbacks<S>() {
            @Override public void onDiscoveryStarted() { started.set(true); }
            @Override public void onServiceFound(S service) { events.add(service); }
            @Override public void onStartDiscoveryFailed(int errorCode) {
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

        Set<Integer> ports = new LinkedHashSet<>();
        Integer lastResolveError = null;
        long end = System.currentTimeMillis() + timeoutMs;
        try {
            while (System.currentTimeMillis() < end) {
                long rem = end - System.currentTimeMillis();
                if (rem <= 0) break;
                Object ev = events.poll(rem, TimeUnit.MILLISECONDS);
                if (ev == null) break;
                if (ev instanceof StartError) {
                    StartError err = (StartError) ev;
                    throw discoveryFailure(type, err.code, localNetworkDenied.getAsBoolean());
                }
                @SuppressWarnings("unchecked")
                S service = (S) ev;
                ResolveResult res = backend.resolve(service, Math.max(500, end - System.currentTimeMillis()));
                if (res.port() > 0) {
                    ports.add(res.port());
                    end = Math.min(end, System.currentTimeMillis() + 700);
                } else if (res.errorCode() != null) {
                    lastResolveError = res.errorCode();
                }
            }
        } finally {
            if (started.get()) {
                try { backend.stopDiscovery(); } catch (RuntimeException ignored) {}
            }
        }
        if (ports.isEmpty() && lastResolveError != null) {
            throw resolveFailure(lastResolveError);
        }
        return new ArrayList<>(ports);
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
                        result.add(resolved(-1, e));
                    }
                    @Override public void onServiceResolved(NsdServiceInfo i) {
                        result.add(resolved(i.getPort(), null));
                    }
                });
            } catch (RuntimeException e) {
                Log.w(TAG, "resolveService threw", e);
                return resolved(-1, -1);
            }
            ResolveResult r = result.poll(timeoutMs, TimeUnit.MILLISECONDS);
            return r == null ? resolved(-1, null) : r;
        }

        private static ResolveResult resolved(int port, Integer errorCode) {
            return new ResolveResult() {
                @Override public int port() { return port; }
                @Override public Integer errorCode() { return errorCode; }
            };
        }
    }
}
