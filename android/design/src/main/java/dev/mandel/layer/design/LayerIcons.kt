package dev.mandel.layer.design

import androidx.annotation.DrawableRes

/**
 * The suite's 24 x 24 icons (docs/VISUAL_LANGUAGE.md §7): 2 dp rounded strokes
 * in a black mask, always tinted where they're used. Draw one with
 * `Icon(painterResource(LayerIcons.Search), ...)`.
 */
object LayerIcons {
    @DrawableRes val LayerMark = R.drawable.pl_layer_mark
    @DrawableRes val Play = R.drawable.pl_play
    @DrawableRes val Pause = R.drawable.pl_pause
    @DrawableRes val SkipBack10 = R.drawable.pl_skip_back_10
    @DrawableRes val SkipForward30 = R.drawable.pl_skip_forward_30
    @DrawableRes val SleepMoon = R.drawable.pl_sleep_moon
    @DrawableRes val SleepMoonFilled = R.drawable.pl_sleep_moon_filled
    @DrawableRes val AutoCachedBolt = R.drawable.pl_auto_cached_bolt
    @DrawableRes val PinnedDownloadCheck = R.drawable.pl_pinned_download_check
    @DrawableRes val Download = R.drawable.pl_download
    @DrawableRes val Search = R.drawable.pl_search
    @DrawableRes val Settings = R.drawable.pl_settings
    @DrawableRes val Refresh = R.drawable.pl_refresh
    @DrawableRes val Sync = R.drawable.pl_sync
    @DrawableRes val Lock = R.drawable.pl_lock
    @DrawableRes val Key = R.drawable.pl_key
    @DrawableRes val Trash = R.drawable.pl_trash
    @DrawableRes val Archive = R.drawable.pl_archive
    @DrawableRes val Filter = R.drawable.pl_filter
    @DrawableRes val Close = R.drawable.pl_close
    @DrawableRes val ExpandContext = R.drawable.pl_expand_context
    @DrawableRes val Back = R.drawable.pl_back
    @DrawableRes val Add = R.drawable.pl_add
    @DrawableRes val More = R.drawable.pl_more
    @DrawableRes val Check = R.drawable.pl_check
    @DrawableRes val Bell = R.drawable.pl_bell
    @DrawableRes val Copy = R.drawable.pl_copy
    @DrawableRes val Devices = R.drawable.pl_devices
    @DrawableRes val Shield = R.drawable.pl_shield
    @DrawableRes val Board = R.drawable.pl_board
    @DrawableRes val Sidebar = R.drawable.pl_sidebar
    @DrawableRes val Clock = R.drawable.pl_clock
    @DrawableRes val Visibility = R.drawable.pl_visibility
    @DrawableRes val VisibilityOff = R.drawable.pl_visibility_off
    @DrawableRes val QrCode = R.drawable.pl_qr_code
    @DrawableRes val Image = R.drawable.pl_image
    @DrawableRes val Link = R.drawable.pl_link
    @DrawableRes val Edit = R.drawable.pl_edit
}
