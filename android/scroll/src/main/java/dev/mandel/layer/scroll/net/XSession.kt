package dev.mandel.layer.scroll.net

import android.webkit.CookieManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keep only a presence flag in memory. Chromium owns and persists all session data. */
internal class XSession(private val read: () -> Boolean = { cookiePresent() }) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var probe: Job? = null
    var signedIn = false
        private set

    suspend fun restore(): Boolean {
        signedIn = withContext(Dispatchers.IO) { read() }
        return signedIn
    }

    fun refresh(onSignedIn: () -> Unit) {
        probe?.cancel()
        probe = scope.launch {
            if (restore()) onSignedIn()
        }
    }

    fun invalidate() {
        probe?.cancel()
        signedIn = false
    }

    fun close() = scope.cancel()

    companion object {
        private fun cookiePresent(): Boolean {
            val cookie = CookieManager.getInstance().getCookie("https://x.com").orEmpty()
            return cookie.contains("auth_token=") || cookie.contains("twid=")
        }
    }
}
