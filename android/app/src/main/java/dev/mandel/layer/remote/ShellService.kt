package dev.mandel.layer.remote

import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.IBinder
import androidx.activity.ComponentActivity
import dev.mandel.layer.client.shell.ILayerShell
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream

/**
 * Lends the uid 2000 helper to Helm (`dev.mandel.layer.helm`) and nobody else,
 * once the owner has allowed it with a fingerprint or PIN ([ShellAccessActivity]).
 * Separate from Remote Agent Access: this never opens the tunnel, and Helm
 * never sees the helper's port or token.
 */
class ShellService : Service() {
    override fun onBind(intent: Intent?): IBinder = object : ILayerShell.Stub() {
        private fun checkCaller() {
            val pkgs = packageManager.getPackagesForUid(Binder.getCallingUid())
            if (pkgs?.singleOrNull() != HELM) throw SecurityException("only Helm may use this")
        }

        override fun state(): Int {
            checkCaller()
            return when {
                !allowed(this@ShellService) -> ILayerShell.NOT_ALLOWED
                HelperBootstrap.pingConfirmed(this@ShellService) == null -> ILayerShell.HELPER_STOPPED
                else -> ILayerShell.READY
            }
        }

        override fun start(command: String): Boolean {
            if (state() != ILayerShell.READY) return false
            val port = HelperBootstrap.savedPort(this@ShellService)
            val token = HelperBootstrap.token(this@ShellService)
            return runCatching {
                HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 10_000).use { s ->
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
        }
    }

    companion object {
        const val HELM = "dev.mandel.layer.helm"
        private fun prefs(ctx: Context) = ctx.getSharedPreferences("shell_access", Context.MODE_PRIVATE)
        fun allowed(ctx: Context) = prefs(ctx).getBoolean(HELM, false)
        fun setAllowed(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(HELM, on).apply()
    }
}

/** "Let Helm run this phone": one fingerprint or PIN, then on to starting the helper if it isn't running. */
class ShellAccessActivity : ComponentActivity() {
    private val cancel = CancellationSignal()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("off", false)) {
            ShellService.setAllowed(this, false)
            return finish()
        }
        if (ShellService.allowed(this)) return next()
        if (savedInstanceState != null) return finish()
        BiometricPrompt.Builder(this)
            .setTitle("Let Helm run this phone")
            .setDescription("Helm will be able to use any app and change settings, until you turn it off in Helm.")
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            .build()
            .authenticate(cancel, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    ShellService.setAllowed(this@ShellAccessActivity, true)
                    next()
                }

                override fun onAuthenticationError(code: Int, message: CharSequence) = finish()
            })
    }

    private fun next() {
        Thread {
            val running = HelperBootstrap.pingConfirmed(applicationContext) != null
            runOnUiThread {
                if (!running) startActivity(RemoteDoorActivity.intent(this))
                finish()
            }
        }.start()
    }
}
