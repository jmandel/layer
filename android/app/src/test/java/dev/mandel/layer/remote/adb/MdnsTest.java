package dev.mandel.layer.remote.adb;

import org.junit.Test;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class MdnsTest {

    @Test
    public void localNetworkPermissionPredicateRespectsSdkAndGrantState() {
        assertFalse(Mdns.needsLocalNetworkPermission(35, true, false));
        assertFalse(Mdns.needsLocalNetworkPermission(36, false, false));
        assertFalse(Mdns.needsLocalNetworkPermission(36, true, true));
        assertTrue(Mdns.needsLocalNetworkPermission(36, true, false));
        assertTrue(Mdns.needsLocalNetworkPermission(37, true, false));

        // Target-SDK-aware predicate: targetSdk 35 on Android 17 must not pre-block mDNS.
        assertFalse(Mdns.needsLocalNetworkPermission(37, 35, true, false));
        assertFalse(Mdns.needsLocalNetworkPermission(36, 36, true, false));
        assertTrue(Mdns.needsLocalNetworkPermission(37, 37, true, false));
        assertFalse(Mdns.needsLocalNetworkPermission(37, 37, true, true));
    }

    @Test
    public void localOnlyRejectsForeignLanHostsAndPrefersLocalAddresses() throws Exception {
        Set<String> localAddrs = new HashSet<>(Collections.singletonList("10.39.0.161"));
        Mdns.Backend<String> backend = new Mdns.Backend<String>() {
            @Override
            public void startDiscovery(String type, Mdns.DiscoveryCallbacks<String> cb) {
                cb.onDiscoveryStarted();
                cb.onServiceFound("foreign-phone");
                cb.onServiceFound("this-phone");
            }

            @Override public void stopDiscovery() {}

            @Override
            public Mdns.ResolveResult resolve(String service, long timeoutMs) {
                if ("foreign-phone".equals(service)) {
                    return new Mdns.ResolveResult() {
                        @Override public int port() { return 44444; }
                        @Override public Integer errorCode() { return null; }
                        @Override public String hostAddress() { return "10.39.0.200"; }
                    };
                }
                return new Mdns.ResolveResult() {
                    @Override public int port() { return 39053; }
                    @Override public Integer errorCode() { return null; }
                    @Override public String hostAddress() { return "10.39.0.161"; }
                };
            }
        };

        List<Integer> localOnlyPorts = Mdns.collectPorts(backend, Mdns.CONNECT, 1_500L, () -> false, localAddrs, true);
        assertEquals(Collections.singletonList(39053), localOnlyPorts);
    }

    @Test
    public void lateOnDiscoveryStartedAfterTimeoutStillCleansUpListener() throws Exception {
        AtomicBoolean stopped = new AtomicBoolean(false);
        final Mdns.DiscoveryCallbacks<String>[] saved = new Mdns.DiscoveryCallbacks[1];
        Mdns.Backend<String> backend = new Mdns.Backend<String>() {
            @Override
            public void startDiscovery(String type, Mdns.DiscoveryCallbacks<String> cb) {
                saved[0] = cb;
            }

            @Override
            public void stopDiscovery() {
                stopped.set(true);
            }

            @Override public Mdns.ResolveResult resolve(String service, long timeoutMs) { return null; }
        };

        List<Integer> ports = Mdns.collectPorts(backend, Mdns.CONNECT, 30L, () -> false, Collections.emptySet(), true);
        assertTrue(ports.isEmpty());
        assertFalse(stopped.get());

        // Late NsdManager callback arrives after timeout -> must immediately invoke stopDiscovery().
        saved[0].onDiscoveryStarted();
        assertTrue("Expected late onDiscoveryStarted to clean up listener", stopped.get());
    }

    @Test
    public void onStartDiscoveryFailedFailsFastWithClearError() throws Exception {
        AtomicBoolean stopped = new AtomicBoolean(false);
        Mdns.Backend<String> backend = new Mdns.Backend<String>() {
            @Override
            public void startDiscovery(String type, Mdns.DiscoveryCallbacks<String> cb) {
                cb.onStartDiscoveryFailed(3);
            }

            @Override
            public void stopDiscovery() {
                stopped.set(true);
            }

            @Override
            public Mdns.ResolveResult resolve(String service, long timeoutMs) {
                throw new AssertionError("should not resolve after start failure");
            }
        };

        long startMs = System.currentTimeMillis();
        try {
            Mdns.collectPorts(backend, Mdns.PAIRING, 6_000L, () -> true);
            fail("Expected IOException on startDiscoveryFailed");
        } catch (IOException e) {
            long elapsed = System.currentTimeMillis() - startMs;
            assertTrue("Expected fast failure, took " + elapsed + "ms", elapsed < 1_000L);
            assertTrue(e.getMessage().contains("Local network permission"));
            assertTrue(e.getMessage().contains("port manually"));
            assertFalse("Should not call stopDiscovery when discovery never started", stopped.get());
        }
    }

    @Test
    public void securityExceptionFromStartDiscoveryProducesLocalNetworkError() throws Exception {
        Mdns.Backend<String> backend = new Mdns.Backend<String>() {
            @Override
            public void startDiscovery(String type, Mdns.DiscoveryCallbacks<String> cb) {
                throw new SecurityException("ACCESS_LOCAL_NETWORK denied");
            }

            @Override public void stopDiscovery() {}
            @Override public Mdns.ResolveResult resolve(String service, long timeoutMs) { return null; }
        };

        try {
            Mdns.collectPorts(backend, Mdns.PAIRING, 6_000L, () -> false);
            fail("Expected IOException on SecurityException");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("Local network permission"));
        }
    }

    @Test
    public void resolveFailurePropagatesWhenNoPortsResolved() throws Exception {
        AtomicBoolean stopped = new AtomicBoolean(false);
        Mdns.Backend<String> backend = new Mdns.Backend<String>() {
            @Override
            public void startDiscovery(String type, Mdns.DiscoveryCallbacks<String> cb) {
                cb.onDiscoveryStarted();
                cb.onServiceFound("adb-pairing-1");
            }

            @Override
            public void stopDiscovery() {
                stopped.set(true);
            }

            @Override
            public Mdns.ResolveResult resolve(String service, long timeoutMs) {
                return new Mdns.ResolveResult() {
                    @Override public int port() { return -1; }
                    @Override public Integer errorCode() { return 4; }
                };
            }
        };

        try {
            Mdns.collectPorts(backend, Mdns.PAIRING, 150L, () -> false);
            fail("Expected IOException when every resolve failed");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("could not read its port"));
            assertTrue(stopped.get());
        }
    }

    @Test
    public void successfulDiscoveryReturnsDeduplicatedPorts() throws Exception {
        AtomicBoolean stopped = new AtomicBoolean(false);
        Mdns.Backend<String> backend = new Mdns.Backend<String>() {
            @Override
            public void startDiscovery(String type, Mdns.DiscoveryCallbacks<String> cb) {
                cb.onDiscoveryStarted();
                cb.onServiceFound("svc-a");
                cb.onServiceFound("svc-b");
            }

            @Override
            public void stopDiscovery() {
                stopped.set(true);
            }

            @Override
            public Mdns.ResolveResult resolve(String service, long timeoutMs) {
                int p = "svc-a".equals(service) ? 36949 : 36949;
                return new Mdns.ResolveResult() {
                    @Override public int port() { return p; }
                    @Override public Integer errorCode() { return null; }
                };
            }
        };

        List<Integer> ports = Mdns.collectPorts(backend, Mdns.PAIRING, 200L, () -> false);
        assertEquals(List.of(36949), ports);
        assertTrue(stopped.get());
    }
}
