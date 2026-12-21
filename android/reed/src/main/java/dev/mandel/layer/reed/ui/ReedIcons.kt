package dev.mandel.layer.reed.ui

import androidx.annotation.DrawableRes
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.reed.R

object ReedIcons {
    @DrawableRes val Back = LayerIcons.Back
    @DrawableRes val Close = LayerIcons.Close
    @DrawableRes val Refresh = LayerIcons.Refresh
    @DrawableRes val Settings = LayerIcons.Settings
    @DrawableRes val Bluesky = R.drawable.ic_reed_bsky
    @DrawableRes val X = R.drawable.ic_reed_x
    @DrawableRes val Reply = R.drawable.ic_reed_reply
    @DrawableRes val Repost = R.drawable.ic_reed_repost
    @DrawableRes val Heart = R.drawable.ic_reed_heart
    @DrawableRes val HeartFilled = R.drawable.ic_reed_heart_filled
    @DrawableRes val Bookmark = R.drawable.ic_reed_bookmark
    @DrawableRes val BookmarkFilled = R.drawable.ic_reed_bookmark_filled
    @DrawableRes val Share = R.drawable.ic_reed_share
    @DrawableRes val OpenExternal = R.drawable.ic_reed_open_external
    @DrawableRes val Feed = R.drawable.ic_reed_feed
    @DrawableRes val Account = R.drawable.ic_reed_account
    @DrawableRes val Read = R.drawable.ic_reed_read
    @DrawableRes val Explain = R.drawable.ic_reed_explain
    @DrawableRes val Copy = R.drawable.ic_reed_copy
}

@Composable
fun ReedIcon(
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
