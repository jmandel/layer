package dev.mandel.layer.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.util.Log
import dev.mandel.layer.remote.adb.AdbConnection
import dev.mandel.layer.remote.adb.AdbKey
import dev.mandel.layer.remote.adb.Mdns
import dev.mandel.layer.remote.adb.Pairing
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

private const val TAG = "LayerHelperBootstrap"

/** Immutable snapshot of the local uid 2000 helper's loopback endpoint and bearer secret. */
data class HelperEndpoint(
    val port: Int,
    val token: String,
)

/** Bounded result of executing a command through a running helper endpoint. */
data class HelperExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val error: String = "",
)

/** Typed failure categories so the UI never blames "Wireless debugging is off" on 5G or bad builds. */
enum class BootstrapFailureKind {
    MISSING_ASSET,
    NO_WIFI,
    LOCAL_NETWORK_PERMISSION,
    WIRELESS_DEBUGGING_UNAVAILABLE,
    AUTH_REJECTED,
    LAUNCH_FAILED,
    CANCELLED,
}

class BootstrapException(
    val kind: BootstrapFailureKind,
    val stage: String,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Manages the phone-side uid 2000 (shell) helper:
 *  - One-time Wireless Debugging pairing (reusing the proven toddler-lock SPAKE2/TLS stack).
 *  - Transactional helper start & self-upgrade:
 *      - Never stops an existing running helper before verifying its replacement is live.
 *      - Never overwrites the saved bearer token or port until the candidate helper answers ping.
 *      - Upgrades an older running helper directly through itself (zero Wi-Fi / zero ADB needed).
 *  - Atomic immutable [HelperEndpoint] reads so callers never observe torn (port, token) pairs.
 */
object HelperBootstrap {
    const val HELPER_VERSION = 2
    private const val PREFS = "remote_door"
    private const val KEY_TOKEN = "helper_token"
    private const val KEY_PORT = "helper_port"
    private const val KEY_PAIRED = "adb_paired"
    private const val ASSET_JAR = "layer-agent-helper.jar"
    private const val REMOTE_JAR = "/data/local/tmp/layer-agent-helper.jar"
    private const val REMOTE_READY = "/data/local/tmp/layer-agent-helper.ready"
    private const val REMOTE_TOK = "/data/local/tmp/layer-agent-helper.tok"
    private const val REMOTE_LOG = "/data/local/tmp/layer-agent-helper.log"
    private const val HELPER_MAIN_CLASS = "dev.mandel.layer.helper.AgentHelperMain"
    private const val MAX_EXEC_CAPTURE_BYTES = 256 * 1024
    private const val STDIN_CHUNK_BYTES = 32 * 1024

    private val endpointLock = Any()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun keyDir(ctx: Context) = File(ctx.filesDir, "remote-adb")

    fun isPaired(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PAIRED, false)

    /** Atomically reads the committed (port, token) snapshot, or null if no valid endpoint is stored. */
    fun currentEndpoint(ctx: Context): HelperEndpoint? = synchronized(endpointLock) {
        val p = prefs(ctx)
        val port = p.getInt(KEY_PORT, 0)
        val tok = p.getString(KEY_TOKEN, null)
        if (port in 1..65535 && tok != null && tok.length >= 48) HelperEndpoint(port, tok) else null
    }

    fun savedPort(ctx: Context): Int = currentEndpoint(ctx)?.port ?: 0

    fun token(ctx: Context): String = synchronized(endpointLock) {
        val p = prefs(ctx)
        val existing = p.getString(KEY_TOKEN, null)
        if (existing != null && existing.length >= 48) return existing
        val fresh = generateToken()
        p.edit().putString(KEY_TOKEN, fresh).commit()
        fresh
    }

    internal fun generateToken(): String {
        val bytes = ByteArray(24) // 192-bit bearer token
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Atomically commits a verified (port, token) pair. Restores prior snapshot if disk commit fails. */
    private fun commitEndpoint(ctx: Context, endpoint: HelperEndpoint): Boolean = synchronized(endpointLock) {
        val p = prefs(ctx)
        val prevPort = p.getInt(KEY_PORT, 0)
        val prevTok = p.getString(KEY_TOKEN, null)
        val prevPaired = p.getBoolean(KEY_PAIRED, false)
        val ok = p.edit()
            .putInt(KEY_PORT, endpoint.port)
            .putString(KEY_TOKEN, endpoint.token)
            .putBoolean(KEY_PAIRED, true)
            .commit()
        if (!ok) {
            p.edit()
                .putInt(KEY_PORT, prevPort)
                .apply {
                    if (prevTok != null) putString(KEY_TOKEN, prevTok) else remove(KEY_TOKEN)
                }
                .putBoolean(KEY_PAIRED, prevPaired)
                .apply()
        }
        ok
    }

    /** Clears only the saved port (leaving pairing intact). */
    private fun clearPort(ctx: Context) = synchronized(endpointLock) {
        prefs(ctx).edit().putInt(KEY_PORT, 0).commit()
    }

    /**
     * Checks whether any attached Android network currently has a physical Wi-Fi transport.
     * Deliberately inspects allNetworks rather than activeNetwork so an active Tailscale VPN
     * never hides an underlying Wi-Fi connection.
     */
    fun hasWifi(ctx: Context): Boolean = runCatching {
        val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
        cm.allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }.getOrDefault(false)

    /**
     * Best-effort read of Settings.Global.adb_wifi_enabled (1 = on, 0 = off, -1 = unreadable).
     * Never used to gate operation; only improves truthful diagnostics when discovery finds nothing.
     */
    fun readAdbWifiEnabled(ctx: Context): Int = runCatching {
        Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", -1)
    }.getOrDefault(-1)

    /**
     * Parses an optional port string (either a bare port like `36949` or `host:port` like
     * `192.0.2.10:36949`). Blank input returns null; invalid non-blank input throws.
     */
    fun parseOptionalPort(raw: String): Int? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val portText = if (trimmed.contains(':')) trimmed.substringAfterLast(':').trim() else trimmed
        val port = portText.toIntOrNull()
        require(port != null && port in 1..65535) {
            "Enter a valid port number (1–65535), or leave Port blank to find it automatically."
        }
        return port
    }

    /**
     * Pairs Layer's RSA-2048 ADB key with Wireless Debugging using the 6-digit pairing code.
     * When [portOverride] is provided, connects straight to `127.0.0.1:<portOverride>` with zero mDNS.
     */
    @Throws(Exception::class)
    fun pair(ctx: Context, code: String, portOverride: Int? = null): String {
        val key = AdbKey.load(keyDir(ctx))
        val guid = pairWith(
            code = code,
            portOverride = portOverride,
            discoverPorts = { Mdns.ports(ctx, Mdns.PAIRING, 6_000, true) },
            performPair = { port, cleanCode ->
                Pairing.pair(key, "127.0.0.1", port, cleanCode).also { g ->
                    Log.i(TAG, "paired with $g on port $port" + if (portOverride != null) " (manual port)" else "")
                }
            },
        )
        prefs(ctx).edit().putBoolean(KEY_PAIRED, true).commit()
        return guid
    }

    /** Core pairing logic decoupled from Android Context / sockets for JVM unit testing. */
    @Throws(Exception::class)
    internal fun pairWith(
        code: String,
        portOverride: Int?,
        discoverPorts: () -> List<Int>,
        performPair: (port: Int, code: String) -> String,
    ): String {
        val trimmed = code.trim()
        require(trimmed.matches(Regex("\\d{6}"))) { "Enter the 6-digit pairing code from Wireless debugging." }
        if (portOverride != null) {
            require(portOverride in 1..65535) {
                "Enter a valid port number (1–65535), or leave Port blank to find it automatically."
            }
            return try {
                performPair(portOverride, trimmed)
            } catch (e: ConnectException) {
                throw IOException(
                    "Could not reach Wireless debugging on port $portOverride. Keep the pairing dialog open and check the port number.",
                    e,
                )
            }
        }
        val ports = discoverPorts()
        if (ports.isEmpty()) {
            throw IOException(
                "No pairing dialog found. Open Wireless debugging -> Pair device with pairing code, and keep it open — or enter the port manually.",
            )
        }
        var last: Exception? = null
        for (port in ports) {
            try {
                return performPair(port, trimmed)
            } catch (e: ConnectException) {
                last = e
            }
        }
        throw last ?: IOException("Could not reach Wireless debugging pairing service.")
    }

    /** Fast local liveness check against the committed ephemeral endpoint (null if not running). */
    fun ping(ctx: Context): Pair<Int, Int>? {
        val ep = currentEndpoint(ctx) ?: return null
        return pingAt(ep.port, ep.token)
    }

    /**
     * Two-attempt local liveness check used while the door is open so a single momentary
     * GC or scheduler blip does not false-close access, while a dead helper fails in ~300 ms.
     */
    fun pingConfirmed(ctx: Context, retryDelayMs: Long = 300L): Pair<Int, Int>? {
        val ep = currentEndpoint(ctx) ?: return null
        pingAt(ep.port, ep.token)?.let { return it }
        if (retryDelayMs > 0L) {
            try {
                Thread.sleep(retryDelayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        val latest = currentEndpoint(ctx) ?: return null
        return pingAt(latest.port, latest.token)
    }

    fun pingAt(port: Int, token: String): Pair<Int, Int>? {
        val deadline = System.currentTimeMillis() + 2_000L
        return try {
            openAuthenticatedSocket(port, token, connectTimeoutMs = 400, readTimeoutMs = 2_000).use { s ->
                val out = s.getOutputStream()
                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 1, """{"op":"ping"}""".toByteArray(StandardCharsets.UTF_8)))
                var version = 0
                var frames = 0
                while (frames++ < 32 && System.currentTimeMillis() < deadline) {
                    val f = DoorFrame.read(inp)
                    if (f.type == DoorFrame.TYPE_STDOUT) {
                        val obj = JSONObject(String(f.payload, StandardCharsets.UTF_8))
                        version = obj.optInt("version", 0)
                    } else if (f.type == DoorFrame.TYPE_CLOSE) {
                        val obj = JSONObject(String(f.payload, StandardCharsets.UTF_8))
                        return if (obj.optInt("exit", 1) == 0 && version > 0) port to version else null
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Executes a shell command on a specific authenticated [endpoint], streaming optional binary
     * [stdin] before sending STDIN_EOF and returning bounded stdout/stderr + exit status.
     */
    @Throws(IOException::class)
    fun execAt(
        endpoint: HelperEndpoint,
        command: String,
        stdin: ByteArray? = null,
        readTimeoutMs: Int = 20_000,
    ): HelperExecResult {
        openAuthenticatedSocket(endpoint.port, endpoint.token, connectTimeoutMs = 1_500, readTimeoutMs = readTimeoutMs).use { s ->
            val out = s.getOutputStream()
            val req = JSONObject().put("op", "exec").put("command", command).toString()
            DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 1, req.toByteArray(StandardCharsets.UTF_8)))
            if (stdin != null && stdin.isNotEmpty()) {
                var off = 0
                while (off < stdin.size) {
                    val n = minOf(STDIN_CHUNK_BYTES, stdin.size - off)
                    val chunk = if (off == 0 && n == stdin.size) stdin else stdin.copyOfRange(off, off + n)
                    DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN, 1, chunk))
                    off += n
                }
            }
            DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN_EOF, 1))
            val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            while (true) {
                val f = DoorFrame.read(inp)
                when (f.type) {
                    DoorFrame.TYPE_STDOUT -> appendBounded(stdout, f.payload, MAX_EXEC_CAPTURE_BYTES)
                    DoorFrame.TYPE_STDERR -> appendBounded(stderr, f.payload, MAX_EXEC_CAPTURE_BYTES)
                    DoorFrame.TYPE_CLOSE -> {
                        val obj = runCatching { JSONObject(String(f.payload, StandardCharsets.UTF_8)) }.getOrNull()
                        return HelperExecResult(
                            exitCode = obj?.optInt("exit", 1) ?: 1,
                            stdout = stdout.toString(StandardCharsets.UTF_8.name()),
                            stderr = stderr.toString(StandardCharsets.UTF_8.name()),
                            error = obj?.optString("error", "").orEmpty(),
                        )
                    }
                }
            }
        }
    }

    private fun appendBounded(dst: ByteArrayOutputStream, data: ByteArray, limit: Int) {
        val rem = limit - dst.size()
        if (rem <= 0 || data.isEmpty()) return
        dst.write(data, 0, minOf(rem, data.size))
    }

    /** Runs a command as the shell user and waits for it. It must detach whatever should go on running. */
    fun start(ctx: Context, command: String): Boolean = runCatching {
        val ep = currentEndpoint(ctx) ?: return false
        execAt(ep, command, stdin = null, readTimeoutMs = 20_000).exitCode == 0
    }.getOrDefault(false)

    /** Sends clean shutdown to a specific helper instance without modifying stored preferences. */
    fun shutdownAt(endpoint: HelperEndpoint) {
        if (endpoint.port !in 1..65535 || endpoint.token.length < 32) return
        runCatching {
            openAuthenticatedSocket(endpoint.port, endpoint.token, connectTimeoutMs = 400, readTimeoutMs = 2_000).use { s ->
                val out = s.getOutputStream()
                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 1, """{"op":"shutdown"}""".toByteArray(StandardCharsets.UTF_8)))
                runCatching { DoorFrame.read(inp) }
            }
        }
    }

    /** Sends clean shutdown to the committed local helper (if any) and clears the stored port. */
    fun stopHelper(ctx: Context) {
        val ep = currentEndpoint(ctx)
        clearPort(ctx)
        if (ep != null) shutdownAt(ep)
    }

    /** Reads and validates the bundled standalone helper JAR before touching any running helper or network. */
    @Throws(BootstrapException::class)
    internal fun readBundledJar(ctx: Context): ByteArray {
        val jarBytes = try {
            ctx.assets.open(ASSET_JAR).use { it.readBytes() }
        } catch (e: IOException) {
            throw BootstrapException(
                kind = BootstrapFailureKind.MISSING_ASSET,
                stage = "check_asset",
                message = "Layer APK is missing bundled asset '$ASSET_JAR' (${e.javaClass.simpleName}). " +
                    "Reinstall a verified Layer build containing the Remote Agent Helper.",
                cause = e,
            )
        }
        if (jarBytes.isEmpty()) {
            throw BootstrapException(
                kind = BootstrapFailureKind.MISSING_ASSET,
                stage = "check_asset",
                message = "Bundled $ASSET_JAR asset is empty.",
            )
        }
        return jarBytes
    }

    /**
     * Starts the detached uid 2000 helper transactionally:
     * 1. If a compatible helper is already answering ping, returns its port immediately.
     * 2. If an older helper is answering ping, self-upgrades it *through itself* (zero Wi-Fi /
     *    zero ADB required) and retires the old instance only after the replacement is verified
     *    and atomically committed.
     * 3. Otherwise cold-starts over local Wireless Debugging (127.0.0.1), checking Wi-Fi and
     *    bundled assets first and committing credentials only after ping verification succeeds.
     */
    @Throws(Exception::class)
    fun startHelper(
        ctx: Context,
        portOverride: Int? = null,
        shouldContinue: () -> Boolean = { true },
    ): Int {
        val existingEp = currentEndpoint(ctx)
        val existingPong = existingEp?.let { pingAt(it.port, it.token) }
        if (existingEp != null && existingPong != null) {
            if (existingPong.second == HELPER_VERSION) return existingEp.port
            // Self-upgrade through the running helper without touching Wi-Fi or ADB.
            val jarBytes = readBundledJar(ctx)
            return upgradeViaExistingHelper(
                oldEndpoint = existingEp,
                jarBytes = jarBytes,
                shouldContinue = shouldContinue,
                execOnOld = { ep, cmd, stdin -> execAt(ep, cmd, stdin) },
                pingCandidate = ::pingAt,
                commit = { ep -> commitEndpoint(ctx, ep) },
                shutdown = ::shutdownAt,
                generateCandidateToken = ::generateToken,
            )
        }

        // Validate bundled asset before any network / ADB operations.
        val jarBytes = readBundledJar(ctx)
        if (!shouldContinue()) {
            throw BootstrapException(BootstrapFailureKind.CANCELLED, "preflight", "Helper startup was cancelled.")
        }

        val key = AdbKey.load(keyDir(ctx))
        val ports = if (portOverride != null) {
            require(portOverride in 1..65535) {
                "Enter a valid port number (1–65535), or leave Port blank to find it automatically."
            }
            listOf(portOverride)
        } else {
            if (!hasWifi(ctx)) {
                throw BootstrapException(
                    kind = BootstrapFailureKind.NO_WIFI,
                    stage = "check_wifi",
                    message = "Waiting for Wi-Fi. Android requires a Wi-Fi connection to start Wireless debugging.",
                )
            }
            val found = try {
                Mdns.ports(ctx, Mdns.CONNECT, 4_000, true)
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                val kind = if (msg.contains("Local network permission", ignoreCase = true)) {
                    BootstrapFailureKind.LOCAL_NETWORK_PERMISSION
                } else {
                    BootstrapFailureKind.WIRELESS_DEBUGGING_UNAVAILABLE
                }
                throw BootstrapException(kind, "mdns_discover", msg.ifBlank { "Could not scan for Wireless debugging." }, e)
            }
            if (found.isEmpty()) {
                val adbWifi = readAdbWifiEnabled(ctx)
                val message = when (adbWifi) {
                    0 -> "Wireless debugging is off. Turn it on in Developer options, or enter the port manually."
                    1 -> "Wireless debugging is on, but Android hasn't started it on this Wi-Fi network yet. Open Wireless debugging to approve this network, or enter the port."
                    else -> "Couldn't find Wireless debugging on this Wi-Fi network. Check Developer options or enter the port shown there."
                }
                throw BootstrapException(BootstrapFailureKind.WIRELESS_DEBUGGING_UNAVAILABLE, "mdns_discover", message)
            }
            found
        }

        return coldStartTransactional(
            ports = ports,
            jarBytes = jarBytes,
            shouldContinue = shouldContinue,
            adbExec = { adbPort, cmd, stdin ->
                String(AdbConnection.exec(key, "127.0.0.1", adbPort, cmd, stdin), StandardCharsets.UTF_8)
            },
            pingCandidate = ::pingAt,
            commit = { ep -> commitEndpoint(ctx, ep) },
            shutdown = ::shutdownAt,
            generateCandidateToken = ::generateToken,
        )
    }

    /** Pure transactional self-upgrade core tested directly on the JVM. */
    @Throws(BootstrapException::class)
    internal fun upgradeViaExistingHelper(
        oldEndpoint: HelperEndpoint,
        jarBytes: ByteArray,
        shouldContinue: () -> Boolean,
        execOnOld: (HelperEndpoint, String, ByteArray?) -> HelperExecResult,
        pingCandidate: (Int, String) -> Pair<Int, Int>?,
        commit: (HelperEndpoint) -> Boolean,
        shutdown: (HelperEndpoint) -> Unit,
        generateCandidateToken: () -> String,
    ): Int {
        if (!shouldContinue()) {
            throw BootstrapException(BootstrapFailureKind.CANCELLED, "upgrade_preflight", "Helper upgrade was cancelled.")
        }
        val candidateToken = generateCandidateToken()
        val stagedJar = "/data/local/tmp/layer-agent-helper.v$HELPER_VERSION.jar"
        val copyCmd = buildCopyCommand(jarBytes.size, stagedJar)
        val copyRes = try {
            execOnOld(oldEndpoint, copyCmd, jarBytes)
        } catch (e: Exception) {
            throw BootstrapException(BootstrapFailureKind.LAUNCH_FAILED, "upgrade_stage_jar", "Failed staging helper v$HELPER_VERSION: ${e.message}", e)
        }
        if (copyRes.exitCode != 0 || !copyRes.stdout.contains("LAYER_JAR_OK")) {
            throw BootstrapException(
                BootstrapFailureKind.LAUNCH_FAILED,
                "upgrade_stage_jar",
                "Failed staging helper v$HELPER_VERSION (exit ${copyRes.exitCode}): ${(copyRes.stdout + " " + copyRes.stderr).trim().take(160)}",
            )
        }

        val launchCmd = buildLaunchCommand(stagedJar)
        val launchRes = try {
            execOnOld(oldEndpoint, launchCmd, "$candidateToken\n".toByteArray(StandardCharsets.UTF_8))
        } catch (e: Exception) {
            throw BootstrapException(BootstrapFailureKind.LAUNCH_FAILED, "upgrade_launch", "Failed launching helper v$HELPER_VERSION: ${e.message}", e)
        }
        val newPort = parseReadyPort(launchRes.stdout)
            ?: throw BootstrapException(
                BootstrapFailureKind.LAUNCH_FAILED,
                "upgrade_launch",
                "Helper v$HELPER_VERSION did not report a port: ${(launchRes.stdout + " " + launchRes.stderr).trim().take(200)}",
            )
        val candidate = HelperEndpoint(newPort, candidateToken)
        return verifyAndCommitCandidate(
            candidate = candidate,
            oldToRetire = oldEndpoint,
            shouldContinue = shouldContinue,
            pingCandidate = pingCandidate,
            commit = commit,
            shutdown = shutdown,
        )
    }

    /** Pure transactional ADB cold-start core tested directly on the JVM. */
    @Throws(BootstrapException::class)
    internal fun coldStartTransactional(
        ports: List<Int>,
        jarBytes: ByteArray,
        shouldContinue: () -> Boolean,
        adbExec: (adbPort: Int, cmd: String, stdin: ByteArray) -> String,
        pingCandidate: (Int, String) -> Pair<Int, Int>?,
        commit: (HelperEndpoint) -> Boolean,
        shutdown: (HelperEndpoint) -> Unit,
        generateCandidateToken: () -> String,
    ): Int {
        val candidateToken = generateCandidateToken()
        val copyCmd = buildCopyCommand(jarBytes.size, REMOTE_JAR)
        val launchCmd = buildLaunchCommand(REMOTE_JAR)

        var lastErr: Exception? = null
        var readyOut: String? = null
        for (adbPort in ports) {
            if (!shouldContinue()) {
                throw BootstrapException(BootstrapFailureKind.CANCELLED, "adb_connect", "Helper startup was cancelled.")
            }
            try {
                val copyOut = adbExec(adbPort, copyCmd, jarBytes)
                if (!copyOut.contains("LAYER_JAR_OK")) {
                    throw BootstrapException(
                        BootstrapFailureKind.LAUNCH_FAILED,
                        "stage_jar",
                        "Failed to stage helper jar on port $adbPort: ${copyOut.trim().take(160)}",
                    )
                }
                readyOut = adbExec(adbPort, launchCmd, "$candidateToken\n".toByteArray(StandardCharsets.UTF_8))
                lastErr = null
                break
            } catch (e: BootstrapException) {
                throw e
            } catch (e: ConnectException) {
                lastErr = e
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                if (msg.contains("Not paired", ignoreCase = true) || msg.contains("TLS refused", ignoreCase = true)) {
                    throw BootstrapException(
                        BootstrapFailureKind.AUTH_REJECTED,
                        "adb_auth",
                        "Wireless debugging rejected Layer's key on port $adbPort. Pair again in Layer.",
                        e,
                    )
                }
                lastErr = e
            }
        }
        if (lastErr != null) {
            val kind = if (lastErr is ConnectException) {
                BootstrapFailureKind.WIRELESS_DEBUGGING_UNAVAILABLE
            } else {
                BootstrapFailureKind.LAUNCH_FAILED
            }
            throw BootstrapException(
                kind = kind,
                stage = "adb_connect",
                message = "Could not connect to Wireless debugging on ${ports.joinToString()}: ${lastErr.message ?: lastErr.javaClass.simpleName}",
                cause = lastErr,
            )
        }

        val parsedPort = parseReadyPort(readyOut.orEmpty())
            ?: throw BootstrapException(
                BootstrapFailureKind.LAUNCH_FAILED,
                "launch_helper",
                "Helper did not report a port: ${readyOut?.trim()?.take(200) ?: "no output"}",
            )

        val candidate = HelperEndpoint(parsedPort, candidateToken)
        return verifyAndCommitCandidate(
            candidate = candidate,
            oldToRetire = null,
            shouldContinue = shouldContinue,
            pingCandidate = pingCandidate,
            commit = commit,
            shutdown = shutdown,
        )
    }

    private fun verifyAndCommitCandidate(
        candidate: HelperEndpoint,
        oldToRetire: HelperEndpoint?,
        shouldContinue: () -> Boolean,
        pingCandidate: (Int, String) -> Pair<Int, Int>?,
        commit: (HelperEndpoint) -> Boolean,
        shutdown: (HelperEndpoint) -> Unit,
    ): Int {
        var verified = false
        for (attempt in 0 until 20) {
            if (!shouldContinue()) {
                shutdown(candidate)
                throw BootstrapException(BootstrapFailureKind.CANCELLED, "verify_ping", "Helper startup was cancelled.")
            }
            val pong = pingCandidate(candidate.port, candidate.token)
            if (pong != null && pong.second == HELPER_VERSION) {
                verified = true
                break
            }
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                shutdown(candidate)
                throw BootstrapException(BootstrapFailureKind.CANCELLED, "verify_ping", "Helper startup interrupted.")
            }
        }
        if (!verified) {
            shutdown(candidate)
            throw BootstrapException(
                BootstrapFailureKind.LAUNCH_FAILED,
                "verify_ping",
                "Helper started on port ${candidate.port} but did not answer ping (see $REMOTE_LOG).",
            )
        }
        // Final liveness check immediately before committing so a helper that died right after boot never retires a healthy one.
        val confirmed = pingCandidate(candidate.port, candidate.token)
        if (confirmed == null || confirmed.second != HELPER_VERSION) {
            shutdown(candidate)
            throw BootstrapException(
                BootstrapFailureKind.LAUNCH_FAILED,
                "verify_ping",
                "Helper on port ${candidate.port} exited before activation (see $REMOTE_LOG).",
            )
        }
        if (!shouldContinue()) {
            shutdown(candidate)
            throw BootstrapException(BootstrapFailureKind.CANCELLED, "commit", "Helper startup was cancelled before commit.")
        }
        if (!commit(candidate)) {
            shutdown(candidate)
            throw BootstrapException(
                BootstrapFailureKind.LAUNCH_FAILED,
                "commit",
                "Could not save helper endpoint to storage.",
            )
        }
        if (oldToRetire != null && oldToRetire.port != candidate.port) {
            shutdown(oldToRetire)
        }
        Log.i(TAG, "uid 2000 helper ready on 127.0.0.1:${candidate.port} (v$HELPER_VERSION)")
        return candidate.port
    }

    internal fun buildCopyCommand(sizeBytes: Int, targetJar: String = REMOTE_JAR): String =
        "sh -c 'head -c $sizeBytes > ${targetJar}.tmp && chmod 0444 ${targetJar}.tmp && mv -f ${targetJar}.tmp $targetJar && echo LAYER_JAR_OK'"

    /**
     * Builds the no-pipeline detached helper launch command: writes the 192-bit token to mode-0600
     * [REMOTE_TOK], detaches `app_process` directly via `setsid` with `</dev/null`, and waits for
     * [REMOTE_READY] before returning.
     */
    internal fun buildLaunchCommand(jarPath: String = REMOTE_JAR): String = "sh -c '" +
        "rm -f $REMOTE_READY $REMOTE_TOK; " +
        "umask 077; " +
        "IFS= read -r TOK; " +
        "printf \"%s\\n\" \"\$TOK\" > $REMOTE_TOK && chmod 0600 $REMOTE_TOK; " +
        "CLASSPATH=$jarPath setsid app_process /system/bin $HELPER_MAIN_CLASS --port 0 --ready-file $REMOTE_READY --token-file $REMOTE_TOK </dev/null >$REMOTE_LOG 2>&1 & " +
        "sleep 1; " +
        "i=0; " +
        "while [ \$i -lt 40 ]; do " +
        "  if [ -s $REMOTE_READY ]; then " +
        "    cat $REMOTE_READY; rm -f $REMOTE_READY; exit 0; " +
        "  fi; " +
        "  sleep 0.1; i=\$((i+1)); " +
        "done; " +
        "rm -f $REMOTE_TOK; cat $REMOTE_LOG; exit 1'"

    /** Parses `PORT=<n> VERSION=<v>` from helper bootstrap output. */
    fun parseReadyPort(output: String): Int? {
        val m = Regex("""PORT=(\d+)""").find(output) ?: return null
        val port = m.groupValues[1].toIntOrNull() ?: return null
        return if (port in 1..65535) port else null
    }

    /** Opens an authenticated local TCP socket to the running uid 2000 helper on 127.0.0.1. */
    @Throws(IOException::class)
    fun openAuthenticatedSocket(
        port: Int,
        token: String,
        connectTimeoutMs: Int = 1_500,
        readTimeoutMs: Int = 0,
    ): Socket {
        val s = Socket()
        s.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
        s.tcpNoDelay = true
        if (readTimeoutMs > 0) s.soTimeout = readTimeoutMs
        DoorFrame.write(s.getOutputStream(), DoorFrame(DoorFrame.TYPE_AUTH, 0, token.toByteArray(StandardCharsets.UTF_8)))
        return s
    }
}
