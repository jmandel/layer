package com.dingdong

import android.app.Application
import com.google.android.material.color.DynamicColors

/** Gives every screen the phone's wallpaper colors on Android 12+; older phones keep the static theme. */
class DingDongApp : Application() {
  override fun onCreate() {
    super.onCreate()
    DynamicColors.applyToActivitiesIfAvailable(this)
  }
}
