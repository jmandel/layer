package dev.mandel.layer.pods.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PodsController
import dev.mandel.layer.pods.ui.Artwork
import dev.mandel.layer.pods.ui.Fmt
import dev.mandel.layer.pods.ui.PodsTheme
import dev.mandel.layer.pods.ui.TwoLineRow
import dev.mandel.layer.pods.ui.UnplayedBadge

/** What a show tile plays: a show's latest or next unplayed, or Up Next / Resume / Suggested. */
class ShowTileConfigActivity : ComponentActivity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    enum class Mode(val label: String, val perShow: Boolean) {
        LATEST("Latest", true), NEXT("Next unplayed", true), QUEUE("Up next", false), RESUME("Resume", false), SUGGESTED("Suggested", false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        widgetId = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        setResult(Activity.RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }
        val current = WidgetPrefs.target(this, widgetId)
        setContent { PodsTheme { Config(current) } }
    }

    private fun save(t: PlayTarget) {
        WidgetPrefs.setTarget(this, widgetId, t)
        val mgr = AppWidgetManager.getInstance(this)
        val id = widgetId
        val app = applicationContext
        Thread { runCatching { mgr.updateAppWidget(id, PodsWidgets.renderTile(app, mgr, id)) } }.start()
        setResult(Activity.RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        finish()
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Config(current: PlayTarget?) {
        val c = PodsController.from(this)
        val home by c.homeState.collectAsState()
        val initial = when (current) {
            is PlayTarget.NextUnplayed -> Mode.NEXT
            PlayTarget.Queue -> Mode.QUEUE
            PlayTarget.Resume -> Mode.RESUME
            PlayTarget.Suggested -> Mode.SUGGESTED
            else -> Mode.LATEST
        }
        var mode by rememberSaveable { mutableStateOf(initial) }
        val now = System.currentTimeMillis()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                Text(
                    "This tile plays…", style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.statusBarsPadding().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp),
                )
                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (m in Mode.entries) FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.label) })
                }
                if (mode.perShow) {
                    Text(
                        "Pick a show", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 4.dp),
                    )
                    val nav = WindowInsets.navigationBars.asPaddingValues()
                    LazyColumn(contentPadding = PaddingValues(bottom = nav.calculateBottomPadding() + 16.dp)) {
                        items(home.feeds, key = { it.id }) { f ->
                            TwoLineRow(
                                title = f.title, subtitle = Fmt.showSubtitle(f, now),
                                tinted = (current as? PlayTarget.Latest)?.feedId == f.id || (current as? PlayTarget.NextUnplayed)?.feedId == f.id,
                                onClick = { save(if (mode == Mode.NEXT) PlayTarget.NextUnplayed(f.id) else PlayTarget.Latest(f.id)) },
                                leading = { m -> Artwork(f.imageUrl, f.title, m) },
                            ) { UnplayedBadge(f.unplayedCount) }
                        }
                    }
                } else {
                    Text(
                        when (mode) {
                            Mode.QUEUE -> "Plays the top of Up Next and shows its art."
                            Mode.RESUME -> "Picks up whatever you were last listening to, on any device."
                            else -> "Plays what you usually listen to at this hour of the week; the art follows along."
                        },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp),
                    )
                    Button(
                        onClick = { save(when (mode) { Mode.QUEUE -> PlayTarget.Queue; Mode.RESUME -> PlayTarget.Resume; else -> PlayTarget.Suggested }) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    ) { Text("Add tile") }
                }
            }
        }
    }
}
