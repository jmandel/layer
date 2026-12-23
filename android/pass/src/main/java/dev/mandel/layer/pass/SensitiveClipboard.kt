package dev.mandel.layer.pass

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import java.util.UUID

/** A separate handler survives Activity recreation. The timer retains no plaintext. */
internal object SensitiveClipboard {
    private val handler = Handler(Looper.getMainLooper())
    private const val OWNER = "dev.mandel.layer.pass.clip"

    fun copy(context: Context, value: String) {
        val clipboard = context.applicationContext.getSystemService(ClipboardManager::class.java)
        val token = UUID.randomUUID().toString()
        val clip = ClipData.newPlainText("Pass", value)
        clip.description.extras = PersistableBundle().apply {
            val sensitive = if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE"
            putBoolean(sensitive, true)
            putString(OWNER, token)
        }
        clipboard.setPrimaryClip(clip)
        handler.postDelayed({
            runCatching {
                if (clipboard.primaryClipDescription?.extras?.getString(OWNER) == token) clipboard.clearPrimaryClip()
            }
        }, 45_000)
    }
}
