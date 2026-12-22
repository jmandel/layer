package dev.mandel.layer.helm

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Does nothing itself. Chrome shows what's in a page only while some
 * accessibility service is on, and the way HelmServer reads screens doesn't
 * count as one. HelmServer switches this on while it has a hidden screen.
 */
class Reader : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
