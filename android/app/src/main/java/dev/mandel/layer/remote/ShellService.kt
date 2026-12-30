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
            if (!allowed(this@ShellService)) return ILayerShell.NOT_ALLOWED
            if (HelperBootstrap.pingConfirmed(this@ShellService) != null) return ILayerShell.READY
            // Authorized Helm call while helper is down: silently reconcile if Wi-Fi is available.
            HelperSupervisor.requestSilentStart(applicationContext, reason = "helm_shell")
            return ILayerShell.HELPER_STOPPED
        }

        override fun start(command: String): Boolean {
            if (state() != ILayerShell.READY) return false
            return HelperBootstrap.start(this@ShellService, command)
        }
    }

    companion object {
        const val HELM = "dev.mandel.layer.helm"
        private fun prefs(ctx: Context) = ctx.getSharedPreferences("shell_access", Context.MODE_PRIVATE)
        fun allowed(ctx: Context) = prefs(ctx).getBoolean(HELM, false)
        fun setAllowed(ctx: Context, on: Boolean) {
            prefs(ctx).edit().putBoolean(HELM, on).apply()
            if (!on) dev.mandel.layer.linux.LinuxHost.invalidatePreviews(ctx)
        }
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
