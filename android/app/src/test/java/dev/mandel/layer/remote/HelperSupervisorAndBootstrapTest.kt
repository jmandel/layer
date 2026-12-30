package dev.mandel.layer.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class HelperSupervisorAndBootstrapTest {
    private val oldEp = HelperEndpoint(port = 41000, token = "a".repeat(48))
    private val newTok = "b".repeat(48)

    @Test
    fun selfUpgradeCommitsNewEndpointBeforeRetiringOldHelper() {
        val events = mutableListOf<String>()
        var committed: HelperEndpoint? = null
        val shutDown = mutableListOf<HelperEndpoint>()

        val port = HelperBootstrap.upgradeViaExistingHelper(
            oldEndpoint = oldEp,
            jarBytes = byteArrayOf(1, 2, 3, 4),
            shouldContinue = { true },
            execOnOld = { ep, cmd, stdin ->
                assertEquals(oldEp, ep)
                if (cmd.contains("LAYER_JAR_OK")) {
                    assertEquals(4, stdin?.size)
                    events.add("stage")
                    HelperExecResult(0, "LAYER_JAR_OK\n", "")
                } else {
                    assertTrue(String(stdin!!).trim() == newTok)
                    events.add("launch")
                    HelperExecResult(0, "PORT=42000 VERSION=${HelperBootstrap.HELPER_VERSION}\n", "")
                }
            },
            pingCandidate = { p, tok ->
                assertEquals(42000, p)
                assertEquals(newTok, tok)
                events.add("ping")
                p to HelperBootstrap.HELPER_VERSION
            },
            commit = { ep ->
                events.add("commit")
                committed = ep
                true
            },
            shutdown = { ep ->
                events.add("shutdown:${ep.port}")
                shutDown.add(ep)
            },
            generateCandidateToken = { newTok },
        )

        assertEquals(42000, port)
        assertEquals(HelperEndpoint(42000, newTok), committed)
        assertEquals(listOf(oldEp), shutDown)
        assertEquals(listOf("stage", "launch", "ping", "ping", "commit", "shutdown:41000"), events)
    }

    @Test
    fun candidateThatDiesBeforeFinalRevalidationDoesNotRetireOldHelper() {
        var pings = 0
        var committed = false
        val shutDown = mutableListOf<HelperEndpoint>()

        try {
            HelperBootstrap.upgradeViaExistingHelper(
                oldEndpoint = oldEp,
                jarBytes = byteArrayOf(1, 2, 3),
                shouldContinue = { true },
                execOnOld = { _, cmd, _ ->
                    if (cmd.contains("LAYER_JAR_OK")) HelperExecResult(0, "LAYER_JAR_OK\n", "")
                    else HelperExecResult(0, "PORT=43002 VERSION=${HelperBootstrap.HELPER_VERSION}\n", "")
                },
                pingCandidate = { p, _ ->
                    pings++
                    if (pings == 1) p to HelperBootstrap.HELPER_VERSION else null
                },
                commit = {
                    committed = true
                    true
                },
                shutdown = { shutDown.add(it) },
                generateCandidateToken = { newTok },
            )
            fail("Expected LAUNCH_FAILED when candidate dies before commit")
        } catch (e: BootstrapException) {
            assertEquals(BootstrapFailureKind.LAUNCH_FAILED, e.kind)
        }

        assertFalse(committed)
        assertEquals(listOf(HelperEndpoint(43002, newTok)), shutDown)
    }

    @Test
    fun selfUpgradeFailurePreservesOldHelperAndNeverCommits() {
        var committed = false
        val shutDown = mutableListOf<HelperEndpoint>()

        try {
            HelperBootstrap.upgradeViaExistingHelper(
                oldEndpoint = oldEp,
                jarBytes = byteArrayOf(1, 2, 3),
                shouldContinue = { true },
                execOnOld = { _, cmd, _ ->
                    if (cmd.contains("LAYER_JAR_OK")) {
                        HelperExecResult(0, "LAYER_JAR_OK\n", "")
                    } else {
                        HelperExecResult(1, "", "boom")
                    }
                },
                pingCandidate = { _, _ -> null },
                commit = {
                    committed = true
                    true
                },
                shutdown = { shutDown.add(it) },
                generateCandidateToken = { newTok },
            )
            fail("Expected BootstrapException")
        } catch (e: BootstrapException) {
            assertEquals(BootstrapFailureKind.LAUNCH_FAILED, e.kind)
        }

        assertFalse("Must never commit on failed upgrade", committed)
        assertTrue("Must never shut down working old helper on failure", shutDown.isEmpty())
    }

    @Test
    fun explicitStopMidUpgradeCancelsAndShutsDownOnlyCandidate() {
        var continueFlag = true
        var committed = false
        val shutDown = mutableListOf<HelperEndpoint>()

        try {
            HelperBootstrap.upgradeViaExistingHelper(
                oldEndpoint = oldEp,
                jarBytes = byteArrayOf(1, 2, 3),
                shouldContinue = { continueFlag },
                execOnOld = { _, cmd, _ ->
                    if (cmd.contains("LAYER_JAR_OK")) HelperExecResult(0, "LAYER_JAR_OK\n", "")
                    else HelperExecResult(0, "PORT=43000 VERSION=${HelperBootstrap.HELPER_VERSION}\n", "")
                },
                pingCandidate = { p, _ ->
                    // Simulate explicit Stop arriving right as candidate verifies.
                    continueFlag = false
                    p to HelperBootstrap.HELPER_VERSION
                },
                commit = {
                    committed = true
                    true
                },
                shutdown = { shutDown.add(it) },
                generateCandidateToken = { newTok },
            )
            fail("Expected CANCELLED BootstrapException")
        } catch (e: BootstrapException) {
            assertEquals(BootstrapFailureKind.CANCELLED, e.kind)
        }

        assertFalse(committed)
        assertEquals(listOf(HelperEndpoint(43000, newTok)), shutDown)
    }

    @Test
    fun commitFailureShutsDownCandidateAndLeavesOldHelperRunning() {
        val shutDown = mutableListOf<HelperEndpoint>()
        try {
            HelperBootstrap.upgradeViaExistingHelper(
                oldEndpoint = oldEp,
                jarBytes = byteArrayOf(1, 2, 3),
                shouldContinue = { true },
                execOnOld = { _, cmd, _ ->
                    if (cmd.contains("LAYER_JAR_OK")) HelperExecResult(0, "LAYER_JAR_OK\n", "")
                    else HelperExecResult(0, "PORT=43001 VERSION=${HelperBootstrap.HELPER_VERSION}\n", "")
                },
                pingCandidate = { p, _ -> p to HelperBootstrap.HELPER_VERSION },
                commit = { false },
                shutdown = { shutDown.add(it) },
                generateCandidateToken = { newTok },
            )
            fail("Expected LAUNCH_FAILED on commit failure")
        } catch (e: BootstrapException) {
            assertEquals(BootstrapFailureKind.LAUNCH_FAILED, e.kind)
        }

        assertEquals(listOf(HelperEndpoint(43001, newTok)), shutDown)
    }

    @Test
    fun coldStartMapsTlsRejectionToAuthRejected() {
        try {
            HelperBootstrap.coldStartTransactional(
                ports = listOf(39053),
                jarBytes = byteArrayOf(1, 2),
                shouldContinue = { true },
                adbExec = { _, _, _ -> throw IOException("Not paired with this phone (TLS refused): bad cert") },
                pingCandidate = { _, _ -> null },
                commit = { true },
                shutdown = {},
                generateCandidateToken = { newTok },
            )
            fail("Expected AUTH_REJECTED")
        } catch (e: BootstrapException) {
            assertEquals(BootstrapFailureKind.AUTH_REJECTED, e.kind)
        }
    }

    @Test
    fun supervisorPolicyEnforcesEligibilityCooldownAndBoundedRetries() {
        val t0 = 1_000_000L
        assertTrue(HelperSupervisorPolicy.shouldAttemptSilentStart(true, true, true, t0, 0L, false))
        assertFalse(HelperSupervisorPolicy.shouldAttemptSilentStart(false, true, true, t0, 0L, false))
        assertFalse(HelperSupervisorPolicy.shouldAttemptSilentStart(true, false, true, t0, 0L, false))
        assertFalse(HelperSupervisorPolicy.shouldAttemptSilentStart(true, true, false, t0, 0L, false))
        assertFalse(HelperSupervisorPolicy.shouldAttemptSilentStart(true, true, true, t0 + 5_000L, t0, false))
        assertTrue(HelperSupervisorPolicy.shouldAttemptSilentStart(true, true, true, t0 + 5_000L, t0, true))
        assertTrue(HelperSupervisorPolicy.shouldAttemptSilentStart(true, true, true, t0 + 16_000L, t0, false))

        assertTrue(HelperSupervisorPolicy.shouldRetryWorker(BootstrapFailureKind.WIRELESS_DEBUGGING_UNAVAILABLE, 0))
        assertTrue(HelperSupervisorPolicy.shouldRetryWorker(BootstrapFailureKind.NO_WIFI, 2))
        assertFalse(HelperSupervisorPolicy.shouldRetryWorker(BootstrapFailureKind.WIRELESS_DEBUGGING_UNAVAILABLE, 3))
        assertFalse(HelperSupervisorPolicy.shouldRetryWorker(BootstrapFailureKind.MISSING_ASSET, 0))
        assertFalse(HelperSupervisorPolicy.shouldRetryWorker(BootstrapFailureKind.AUTH_REJECTED, 0))
    }

    @Test
    fun waitingForWifiSnapshotAndLabelsAreTruthful() {
        val on5gStopped = DoorSnapshot(
            paired = true,
            helperStatus = HelperStatus.Stopped,
            wifiConnected = false,
            autoStartHelper = true,
        )
        assertTrue(on5gStopped.waitingForWifi)
        assertEquals("Waiting for Wi-Fi", DoorLabels.tileSubtitle(on5gStopped, 1_700_000_000_000L))
        assertEquals("Remote agent access · Waiting for Wi-Fi", DoorLabels.homeEntry(on5gStopped, 1_700_000_000_000L))

        val on5gRunning = on5gStopped.copy(helperStatus = HelperStatus.Running(41173, 2))
        assertFalse(on5gRunning.waitingForWifi)
        assertEquals("Off", DoorLabels.tileSubtitle(on5gRunning, 1_700_000_000_000L))
    }
}
