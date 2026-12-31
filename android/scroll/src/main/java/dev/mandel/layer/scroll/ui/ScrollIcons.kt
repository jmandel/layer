package dev.mandel.layer.scroll.ui

import androidx.annotation.DrawableRes
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.scroll.R

object ScrollIcons {
    @DrawableRes val Thread = R.drawable.ic_scroll_thread
    @DrawableRes val Article = R.drawable.ic_scroll_article
    @DrawableRes val ContinueThread = R.drawable.ic_scroll_continue_thread
    @DrawableRes val Unfold = R.drawable.ic_scroll_unfold
    @DrawableRes val Collapse = R.drawable.ic_scroll_collapse
    @DrawableRes val Earlier = R.drawable.ic_scroll_earlier
    @DrawableRes val Check = R.drawable.ic_scroll_check
    @DrawableRes val Back = LayerIcons.Back
    @DrawableRes val Close = LayerIcons.Close
    @DrawableRes val Refresh = LayerIcons.Refresh
    @DrawableRes val Settings = LayerIcons.Settings
    @DrawableRes val Bluesky = R.drawable.ic_scroll_bsky
    @DrawableRes val X = R.drawable.ic_scroll_x
    @DrawableRes val Reply = R.drawable.ic_scroll_reply
    @DrawableRes val Repost = R.drawable.ic_scroll_repost
    @DrawableRes val Heart = R.drawable.ic_scroll_heart
    @DrawableRes val HeartFilled = R.drawable.ic_scroll_heart_filled
    @DrawableRes val Bookmark = R.drawable.ic_scroll_bookmark
    @DrawableRes val BookmarkFilled = R.drawable.ic_scroll_bookmark_filled
    @DrawableRes val Share = R.drawable.ic_scroll_share
    @DrawableRes val OpenExternal = R.drawable.ic_scroll_open_external
    @DrawableRes val Feed = R.drawable.ic_scroll_feed
    @DrawableRes val Account = R.drawable.ic_scroll_account
    @DrawableRes val Read = R.drawable.ic_scroll_read
    @DrawableRes val Explain = R.drawable.ic_scroll_explain
    @DrawableRes val Expand = R.drawable.ic_scroll_expand
    @DrawableRes val Copy = LayerIcons.Copy
}

@Composable
fun ScrollIcon(
    @DrawableRes icon: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    Icon(
        painter = painterResource(icon),
        contentDescription = contentDescription,
        modifier = modifier,
        tint = tint,
    )
}
