package dev.mandel.layer.remote.adb;

import org.junit.Test;

import java.io.IOException;
import java.util.List;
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
