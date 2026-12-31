package dev.mandel.layer.pods.ui

import androidx.annotation.DrawableRes
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.pods.R

/**
 * Pods 24x24 rounded vector icons: reuses canonical glyphs from `:design`
 * ([LayerIcons]) and supplies Pods-specific glyphs without pulling in
 * `material-icons-extended`.
 */
internal object PodsIcons {
    @DrawableRes val Add = LayerIcons.Add
    @DrawableRes val AddToHomeScreen = R.drawable.ic_pods_add_to_home
    @DrawableRes val Archive = LayerIcons.Archive
    @DrawableRes val ArrowBack = LayerIcons.Back
    @DrawableRes val Backspace = R.drawable.ic_pods_backspace
    @DrawableRes val Bedtime = LayerIcons.SleepMoon
    @DrawableRes val BedtimeActive = LayerIcons.SleepMoonFilled
    @DrawableRes val Chapters = R.drawable.ic_pods_chapters
    @DrawableRes val Check = LayerIcons.Check
    @DrawableRes val CheckCircle = R.drawable.ic_pods_check_circle
    @DrawableRes val ChevronRight = R.drawable.ic_pods_chevron_right
    @DrawableRes val Clear = LayerIcons.Close
    @DrawableRes val Close = LayerIcons.Close
    @DrawableRes val CloudDone = R.drawable.ic_pods_cloud_done
    @DrawableRes val CloudOff = R.drawable.ic_pods_cloud_off
    @DrawableRes val Delete = LayerIcons.Trash
    @DrawableRes val DoNotDisturbOn = R.drawable.ic_pods_do_not_disturb
    @DrawableRes val DoneAll = R.drawable.ic_pods_done_all
    @DrawableRes val Download = LayerIcons.Download
    @DrawableRes val Downloading = R.drawable.ic_pods_downloading
    @DrawableRes val DragHandle = R.drawable.ic_pods_drag_handle
    @DrawableRes val ErrorOutline = R.drawable.ic_pods_error_outline
    @DrawableRes val ExpandLess = R.drawable.ic_pods_expand_less
    @DrawableRes val ExpandMore = R.drawable.ic_pods_expand_more
    @DrawableRes val FileOpen = R.drawable.ic_pods_file_open
    @DrawableRes val FileUpload = R.drawable.ic_pods_file_upload
    @DrawableRes val Forward30 = LayerIcons.SkipForward30
    @DrawableRes val GridView = R.drawable.ic_pods_grid_view
    @DrawableRes val Info = R.drawable.ic_pods_info
    @DrawableRes val Layers = LayerIcons.LayerMark
    @DrawableRes val Link = LayerIcons.Link
    @DrawableRes val OfflineBolt = LayerIcons.AutoCachedBolt
    @DrawableRes val OfflinePin = LayerIcons.PinnedDownloadCheck
    @DrawableRes val Pause = LayerIcons.Pause
    @DrawableRes val PlayArrow = LayerIcons.Play
    @DrawableRes val Podcasts = R.drawable.ic_pods_podcasts
    @DrawableRes val PushPin = R.drawable.ic_pods_push_pin
    @DrawableRes val QueueMusic = R.drawable.ic_pods_queue
    @DrawableRes val RadioButtonUnchecked = R.drawable.ic_pods_circle_outline
    @DrawableRes val Refresh = LayerIcons.Refresh
    @DrawableRes val Remove = R.drawable.ic_pods_remove
    @DrawableRes val RemoveDone = R.drawable.ic_pods_remove_done
    @DrawableRes val Replay = R.drawable.ic_pods_replay
    @DrawableRes val Replay10 = LayerIcons.SkipBack10
    @DrawableRes val Schedule = R.drawable.ic_pods_schedule
    @DrawableRes val Search = LayerIcons.Search
    @DrawableRes val SelectAll = R.drawable.ic_pods_select_all
    @DrawableRes val Settings = LayerIcons.Settings
    @DrawableRes val Smartphone = R.drawable.ic_pods_smartphone
    @DrawableRes val Sort = R.drawable.ic_pods_sort
    @DrawableRes val Speed = R.drawable.ic_pods_speed
    @DrawableRes val StarFilled = R.drawable.ic_star_filled
    @DrawableRes val StarOutline = R.drawable.ic_star_outline
    @DrawableRes val Sync =LayerIcons.Sync
    @DrawableRes val SyncProblem = R.drawable.ic_pods_sync_problem
    @DrawableRes val Tune = R.drawable.ic_pods_tune
    @DrawableRes val Unarchive = R.drawable.ic_pods_unarchive
    @DrawableRes val ViewList = R.drawable.ic_pods_view_list

    // Phase 2: transcripts, quotes, filters and the taste profile.
    @DrawableRes val Copy = LayerIcons.Copy
    @DrawableRes val Edit = LayerIcons.Edit
    @DrawableRes val Filter = LayerIcons.Filter
    @DrawableRes val More = LayerIcons.More
    @DrawableRes val Quote = R.drawable.ic_pods_quote
    @DrawableRes val Taste = R.drawable.ic_pods_taste
    @DrawableRes val Transcript = R.drawable.ic_pods_transcript
}

@Composable
internal fun PodsIcon(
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
