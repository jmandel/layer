package com.dingdong.ui

import android.content.Context
import android.content.res.ColorStateList
import android.util.AttributeSet
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.annotation.DrawableRes
import androidx.annotation.StyleRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.ImageViewCompat
import com.google.android.material.color.MaterialColors

/** A LinearLayout that stops growing at a readable width, for the open Fold. */
class ColumnLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
  private val maxWidth = context.dp(560)

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    val spec = if (MeasureSpec.getSize(widthMeasureSpec) > maxWidth) {
      MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.getMode(widthMeasureSpec))
    } else widthMeasureSpec
    super.onMeasure(spec, heightMeasureSpec)
  }
}

internal fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

internal fun Context.themeColor(@AttrRes attr: Int): Int = MaterialColors.getColor(this, attr, "DingDong")

internal fun Context.styledText(s: CharSequence, @StyleRes style: Int) = TextView(this, null, 0, style).apply { text = s }

/** A status icon; [description] is read aloud, or null when the text beside it already says the same. */
internal fun Context.statusIcon(@DrawableRes icon: Int, tint: Int, description: String?) = ImageView(this).apply {
  setImageResource(icon)
  ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(tint))
  contentDescription = description
  if (description == null) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/**
 * Keeps an edge-to-edge screen clear of the system bars and any cutout. The
 * bottom inset goes to [bottom]: the scrolling content, or a fixed button bar.
 */
internal fun applySafeInsets(root: View, bottom: View, extraBottom: Int) {
  ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
    val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
    v.updatePadding(left = safe.left, top = safe.top, right = safe.right)
    bottom.updatePadding(bottom = safe.bottom + extraBottom)
    WindowInsetsCompat.CONSUMED
  }
}
