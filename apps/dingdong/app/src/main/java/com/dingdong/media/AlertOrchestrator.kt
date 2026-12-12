package com.dingdong.media

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object AlertOrchestrator {
  private val scope = CoroutineScope(Dispatchers.Default)
  private val gate = Mutex()
  private var lastKey: String? = null
  private var lastAt = 0L

  fun trigger(context: Context, reason: String, label: String) {
    // The same notification often arrives twice within moments; one alert is enough.
    val key = "$reason|$label"
    val now = SystemClock.elapsedRealtime()
    synchronized(this) {
      if (key == lastKey && now - lastAt < 10_000) return
      lastKey = key
      lastAt = now
    }
    scope.launch {
      gate.withLock {
        val audio = AudioControllerMediaOnly(context)
        try {
          audio.prepare()
          SoundPlayer.playOnce(context)
        } finally {
          audio.restore()
        }
      }
    }
  }
}