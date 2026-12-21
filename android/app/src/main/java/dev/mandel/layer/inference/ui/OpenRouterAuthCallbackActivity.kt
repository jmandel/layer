package dev.mandel.layer.inference.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Narrow BROWSABLE trampoline for OpenRouter OAuth PKCE callbacks (`layer://auth/openrouter`).
 *
 * Isolates the exported BROWSABLE intent filter from [AiModelsActivity], which stays protected
 * by `dev.mandel.layer.ACCESS`.
 */
class OpenRouterAuthCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        if (uri != null && uri.scheme == "layer" && uri.host == "auth" && uri.path == "/openrouter") {
            val forward = Intent(this, AiModelsActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = uri
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(forward)
        }
        finish()
    }
}
