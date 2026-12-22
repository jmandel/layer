package dev.mandel.layer.remote

import android.content.Context
import android.util.Log
import dev.mandel.layer.remote.adb.AdbConnection
import dev.mandel.layer.remote.adb.AdbKey
import dev.mandel.layer.remote.adb.Mdns
import dev.mandel.layer.remote.adb.Pairing
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

private const val TAG = "LayerHelperBootstrap"

/**
 * Manages the phone-side uid 2000 (shell) helper:
 *  - One-time Wireless Debugging pairing (reusing the proven toddler-lock SPAKE2/TLS stack).
 *  - Once-per-reboot helper start: copies standalone `assets/layer-agent-helper.jar` to
 *    `/data/local/tmp/layer-agent-helper.jar` (0444 read-only so Android 14–17 allows DEX
 *    loading AND self-updating `dev.mandel.layer` via `pm install -r` never breaks CLASSPATH),
 *    then launches `setsid app_process` passing the 192-bit bearer token strictly over stdin.
 *  - Local authenticated connections to `127.0.0.1:<ephemeral_port>`.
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

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun keyDir(ctx: Context) = File(ctx.filesDir, "remote-adb")

    fun isPaired(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PAIRED, false)

    fun savedPort(ctx: Context): Int = prefs(ctx).getInt(KEY_PORT, 0)

    @Synchronized
    fun token(ctx: Context): String {
        val p = prefs(ctx)
        val existing = p.getString(KEY_TOKEN, null)
        if (existing != null && existing.length >= 48) return existing
        return rotateToken(ctx)
    }

    @Synchronized
    private fun rotateToken(ctx: Context): String {
        val bytes = ByteArray(24) // 192-bit bearer token
        SecureRandom().nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        prefs(ctx).edit().putString(KEY_TOKEN, hex).commit()
        return hex
    }

    /**
     * Parses an optional port string (either a bare port like `36949` or `host:port` like
     * `100.92.187.79:36949`). Blank input returns null; invalid non-blank input throws.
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
            discoverPorts = { Mdns.ports(ctx, Mdns.PAIRING, 6_000) },
            performPair = { port, cleanCode ->
                Pairing.pair(key, "127.0.0.1", port, cleanCode).also { g ->
                    Log.i(TAG, "paired with $g on port $port" + if (portOverride != null) " (manual port)" else "")
                }
            },
        )
        prefs(ctx).edit().putBoolean(KEY_PAIRED, true).apply()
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

    /** Fast local liveness check against the saved ephemeral port (null if not running). */
    fun ping(ctx: Context): Pair<Int, Int>? {
        val port = savedPort(ctx)
        if (port <= 0) return null
        return pingAt(port, token(ctx))
    }

    /**
     * Two-attempt local liveness check used while the door is open so a single momentary
     * GC or scheduler blip does not false-close access, while a dead helper fails in ~300 ms.
     */
    fun pingConfirmed(ctx: Context, retryDelayMs: Long = 300L): Pair<Int, Int>? {
        ping(ctx)?.let { return it }
        if (savedPort(ctx) <= 0) return null
        if (retryDelayMs > 0L) {
            try {
                Thread.sleep(retryDelayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return ping(ctx)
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

    /** Runs a command as the shell user and waits for it. It must detach whatever should go on running. */
    fun start(ctx: Context, command: String): Boolean = runCatching {
        openAuthenticatedSocket(savedPort(ctx), token(ctx), readTimeoutMs = 20_000).use { s ->
            val req = JSONObject().put("op", "exec").put("command", command).toString()
            DoorFrame.write(s.getOutputStream(), DoorFrame(DoorFrame.TYPE_REQ_OPEN, 1, req.toByteArray()))
            DoorFrame.write(s.getOutputStream(), DoorFrame(DoorFrame.TYPE_STDIN_EOF, 1))
            val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
            while (true) {
                val f = DoorFrame.read(inp)
                if (f.type == DoorFrame.TYPE_CLOSE) return@use JSONObject(String(f.payload)).optInt("exit", 1) == 0
            }
            @Suppress("UNREACHABLE_CODE") false
        }
    }.getOrDefault(false)

    /** Sends clean shutdown to the running local helper (if any). */
    fun stopHelper(ctx: Context) {
        val port = savedPort(ctx)
        if (port <= 0) return
        runCatching {
            openAuthenticatedSocket(port, token(ctx), connectTimeoutMs = 400, readTimeoutMs = 2_000).use { s ->
                val out = s.getOutputStream()
                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 1, """{"op":"shutdown"}""".toByteArray(StandardCharsets.UTF_8)))
                runCatching { DoorFrame.read(inp) }
            }
        }
        prefs(ctx).edit().putInt(KEY_PORT, 0).apply()
    }

    /**
     * Starts the detached uid 2000 helper over Wireless Debugging once per reboot.
     * After this returns, Wireless Debugging can immediately stay OFF — the helper stays
     * alive across home Wi-Fi, foreign Wi-Fi, and 5G/LTE.
     */
    @Throws(Exception::class)
    fun startHelper(ctx: Context, portOverride: Int? = null): Int {
        ping(ctx)?.let { (port, ver) ->
            if (ver == HELPER_VERSION) return port
            stopHelper(ctx)
        }

        val key = AdbKey.load(keyDir(ctx))
        val ports = if (portOverride != null) {
            require(portOverride in 1..65535) {
                "Enter a valid port number (1–65535), or leave Port blank to find it automatically."
            }
            listOf(portOverride)
        } else {
            val found = Mdns.ports(ctx, Mdns.CONNECT, 5_000)
            if (found.isEmpty()) {
                throw IOException("Wireless debugging is off. Turn it on briefly in Developer options (requires Wi-Fi), or enter the port shown on the Wireless debugging screen.")
            }
            found
        }

        val jarBytes = ctx.assets.open(ASSET_JAR).use { it.readBytes() }
        if (jarBytes.isEmpty()) throw IOException("Bundled $ASSET_JAR asset is empty.")

        // Fresh 192-bit bearer token written to mode-0600 file (immediately unlinked by helper; never in `ps` argv).
        val freshToken = rotateToken(ctx)

        val copyCmd = "sh -c 'head -c ${jarBytes.size} > ${REMOTE_JAR}.tmp && chmod 0444 ${REMOTE_JAR}.tmp && mv -f ${REMOTE_JAR}.tmp $REMOTE_JAR && echo LAYER_JAR_OK'"
        val launchCmd = buildLaunchCommand()

        var lastErr: Exception? = null
        var readyOut: String? = null
        for (adbPort in ports) {
            try {
                val copyOut = String(AdbConnection.exec(key, "127.0.0.1", adbPort, copyCmd, jarBytes), StandardCharsets.UTF_8)
                if (!copyOut.contains("LAYER_JAR_OK")) {
                    throw IOException("Failed to stage helper jar: ${copyOut.trim()}")
                }
                readyOut = String(
                    AdbConnection.exec(key, "127.0.0.1", adbPort, launchCmd, "$freshToken\n".toByteArray(StandardCharsets.UTF_8)),
                    StandardCharsets.UTF_8,
                )
                lastErr = null
                break
            } catch (e: ConnectException) {
                lastErr = e
            }
        }
        if (lastErr != null) throw lastErr

        val parsedPort = parseReadyPort(readyOut.orEmpty())
            ?: throw IOException("Helper did not report a port: ${readyOut?.trim()?.take(200) ?: "no output"}")

        prefs(ctx).edit()
            .putInt(KEY_PORT, parsedPort)
            .putBoolean(KEY_PAIRED, true)
            .apply()

        repeat(20) {
            val pong = pingAt(parsedPort, freshToken)
            if (pong != null && pong.second == HELPER_VERSION) {
                Log.i(TAG, "uid 2000 helper ready on 127.0.0.1:$parsedPort (v${pong.second})")
                return parsedPort
            }
            Thread.sleep(100)
        }
        throw IOException("Helper started on port $parsedPort but did not answer ping (see $REMOTE_LOG).")
    }

    /**
     * Builds the no-pipeline detached helper launch command: writes the 192-bit token to mode-0600
     * [REMOTE_TOK], detaches `app_process` directly via `setsid` with `</dev/null`, and waits for
     * [REMOTE_READY] before returning.
     */
    internal fun buildLaunchCommand(): String = "sh -c '" +
        "rm -f $REMOTE_READY $REMOTE_TOK; " +
        "umask 077; " +
        "IFS= read -r TOK; " +
        "printf \"%s\\n\" \"\$TOK\" > $REMOTE_TOK && chmod 0600 $REMOTE_TOK; " +
        "CLASSPATH=$REMOTE_JAR setsid app_process /system/bin $HELPER_MAIN_CLASS --port 0 --ready-file $REMOTE_READY --token-file $REMOTE_TOK </dev/null >$REMOTE_LOG 2>&1 & " +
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
