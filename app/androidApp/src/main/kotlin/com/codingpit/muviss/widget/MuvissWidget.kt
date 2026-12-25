package com.codingpit.muviss.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.material3.ColorProviders
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.codingpit.muviss.MainActivity
import com.codingpit.muviss.R
import com.codingpit.muviss.core.designsystem.theme.muvissColorScheme
import com.codingpit.muviss.feature.progress.api.ProgressApi
import com.codingpit.muviss.models.EpisodeId
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * The "Watch next" home-screen widget (EPIC 22): the shows in progress, each
 * with its next unseen aired episode and a one-tap tick.
 *
 * A Glance receiver runs inside the app's own process, so it resolves its
 * dependencies from the global Koin started by `MuvissApplication.onCreate`,
 * exactly as `NewEpisodesWorker` does — no custom factory, no second graph.
 *
 * The list comes from [ProgressApi.observeWatchNext], the same call the
 * Progress tab makes, so the widget cannot drift from the screen it mirrors.
 * It reads a single value rather than collecting: a widget is redrawn by a
 * push (see `GlanceWidgetRefresher`), never by holding a subscription open in
 * a process the system is free to kill.
 */
class MuvissWidget :
    GlanceAppWidget(),
    KoinComponent {

    private val progressApi: ProgressApi by inject()

    override val stateDefinition = PreferencesGlanceStateDefinition

    /**
     * `Exact` rather than the default `Single`: under `Single`, `LocalSize`
     * reports the widget's *minimum* size no matter how large the person has
     * actually made it, so [WidgetSize.forHeightDp] would answer `SMALL`
     * forever and a five-row widget would draw one row.
     */
    override val sizeMode = SizeMode.Exact

    /**
     * Both the watch-next list and the Undo marker are read *inside* the
     * composition, and that is not a style choice.
     *
     * `provideContent` composes and then suspends for the lifetime of the
     * session, so a later `update()` recomposes the composition it already
     * has — it does not re-enter this function. Anything captured out here
     * before `provideContent` is therefore frozen for as long as the session
     * lives, which showed up as a widget that wrote the tick and then went on
     * displaying the episode it had just ticked. Read as state, the same
     * `Flow` that drives the Progress tab drives the widget, and the row
     * advances on its own.
     */
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            val items by progressApi.observeWatchNext().collectAsState(initial = emptyList())
            val marker = currentState<Preferences>()
            val justTicked = parseEpisodeId(marker[JustTickedKey])
            val justTickedTitle = marker[JustTickedTitleKey]

            GlanceTheme(colors = MuvissGlanceColors) {
                val heightDp = LocalSize.current.height.value.toInt()
                val fontScale = LocalContext.current.resources.configuration.fontScale
                val size = WidgetSize.forHeightDp(heightDp, fontScale)
                WidgetBody(
                    ui = watchNextWidgetUi(items, size, justTicked, justTickedTitle),
                    verticalPadding = widgetVerticalPaddingDp(heightDp, fontScale).dp,
                )
            }
        }
    }

    private companion object {
        /**
         * The app's own amber, not the system's wallpaper colours: a widget
         * that adopts Material You stops being recognisably Muviss on a home
         * screen full of other widgets, and the iOS widget has no equivalent
         * to adopt, so the two platforms would stop matching each other too.
         */
        val MuvissGlanceColors = ColorProviders(
            light = muvissColorScheme(darkTheme = false),
            dark = muvissColorScheme(darkTheme = true),
        )
    }
}

/** Registers [MuvissWidget] with the app-widget host. See `AndroidManifest.xml`. */
class MuvissWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = MuvissWidget()
}

@Composable
private fun WidgetBody(ui: WatchNextWidgetUi, verticalPadding: Dp) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(GlanceTheme.colors.background)
            .cornerRadius(16.dp)
            .padding(horizontal = WIDGET_PADDING_DP.dp, vertical = verticalPadding),
    ) {
        when (ui) {
            is WatchNextWidgetUi.Rows -> ui.rows.forEach { row ->
                WidgetRowView(row)
                Spacer(GlanceModifier.height(ROW_GAP_DP.dp))
            }

            is WatchNextWidgetUi.Empty -> EmptyView(ui)
        }
    }
}

/**
 * The empty state. Tapping anywhere on it does what [WatchNextWidgetUi.Empty.action] says: with nothing in
 * progress that is the Pick Session (#700), which also gets a visible "What's next?" so the tap is discoverable.
 */
@Composable
private fun EmptyView(ui: WatchNextWidgetUi.Empty) {
    val context = LocalContext.current
    val (title, body) = when (ui) {
        WatchNextWidgetUi.Empty.NOTHING_IN_PROGRESS ->
            context.getString(R.string.widget_nothing_title) to context.getString(R.string.widget_nothing_body)

        WatchNextWidgetUi.Empty.NO_CATALOG_YET ->
            context.getString(R.string.widget_no_catalog_title) to context.getString(R.string.widget_no_catalog_body)
    }
    val tap = when (ui.action) {
        EmptyAction.OPEN_NEXT_PICK -> actionStartActivity<MainActivity>(actionParametersOf(OpenNextPickKey to true))
        EmptyAction.OPEN_APP -> actionStartActivity<MainActivity>()
    }
    Column(
        modifier = GlanceModifier.fillMaxSize().clickable(tap),
        verticalAlignment = Alignment.CenterVertically,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = TextStyle(color = GlanceTheme.colors.onBackground, fontWeight = FontWeight.Medium))
        Text(body, style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 12.sp), maxLines = 2)
        if (ui.action == EmptyAction.OPEN_NEXT_PICK) {
            Spacer(GlanceModifier.height(8.dp))
            Text(
                context.getString(R.string.widget_next_pick),
                style = TextStyle(color = GlanceTheme.colors.onPrimary, fontWeight = FontWeight.Medium, fontSize = 12.sp),
                modifier = GlanceModifier
                    .background(GlanceTheme.colors.primary)
                    .cornerRadius(12.dp)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun WidgetRowView(row: WidgetRow) {
    // A button brings its own height, so it takes that space from the row's padding and the row does not grow.
    // With a large font the text is the taller of the two, so a row without a button takes the same padding.
    val largeFont = LocalContext.current.resources.configuration.fontScale > 1f
    val verticalPadding = if (row.undoable != null || row.tickable != null || largeFont) 4.dp else 10.dp
    Row(
        modifier = GlanceModifier
            .fillMaxWidth()
            .background(GlanceTheme.colors.surfaceVariant)
            .cornerRadius(12.dp)
            .padding(horizontal = 10.dp, vertical = verticalPadding)
            .clickable(
                actionStartActivity<MainActivity>(
                    // Reuses the extra EPIC 5's notifications already send, so
                    // tapping a widget row lands on the same screen a "new
                    // episode" notification does.
                    parameters = actionParametersOf(DeepLinkMediaIdKey to row.mediaId),
                ),
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(GlanceModifier.defaultWeight()) {
            Text(
                row.title,
                style = TextStyle(color = GlanceTheme.colors.onSurface, fontWeight = FontWeight.Medium),
                maxLines = 1,
            )
            Text(
                row.subtitle(LocalContext.current),
                style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 12.sp),
                maxLines = 1,
            )
        }
        Spacer(GlanceModifier.width(8.dp))
        RowAction(row)
    }
}

@Composable
private fun RowAction(row: WidgetRow) {
    val undoable = row.undoable
    val tickable = row.tickable
    when {
        undoable != null -> WidgetButton(
            label = LocalContext.current.getString(R.string.widget_undo),
            onClick = actionRunCallback<UndoTickAction>(actionParametersOf(EpisodeIdKey to undoable.toString())),
        )

        tickable != null -> WidgetButton(
            label = LocalContext.current.getString(R.string.widget_seen),
            onClick = actionRunCallback<TickAction>(actionParametersOf(EpisodeIdKey to tickable.toString())),
        )

        else -> Unit
    }
}

/** A small pill inside a tap target of the minimum size, so a near miss ticks rather than opens the app. */
@Composable
private fun WidgetButton(label: String, onClick: Action) {
    Box(
        modifier = GlanceModifier.height(MinTouchTarget).clickable(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = TextStyle(color = GlanceTheme.colors.onPrimary, fontWeight = FontWeight.Medium, fontSize = 12.sp),
            modifier = GlanceModifier
                .background(GlanceTheme.colors.primary)
                .cornerRadius(12.dp)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

private val MinTouchTarget = 48.dp

/**
 * The line under the title. The row that was just ticked names the episode it
 * marked, so the confirmation says what happened rather than only that
 * something did.
 *
 * This is copy, not motion, so it is deliberately not gated by
 * `FeatureFlags.tickAnimationsActive` (EPIC 52): with "Animate episode ticks"
 * off the widget still says what was marked, as the milestone snackbar does.
 * Glance has no animation to gate in any case. The line lasts exactly as long
 * as Undo does, until the next refresh clears the marker (`GlanceWidgetRefresher`).
 */
private fun WidgetRow.subtitle(context: Context): String = when {
    tickedLabel != null -> context.getString(R.string.widget_marked_episode, tickedLabel)
    episodeLabel == null -> context.getString(R.string.widget_open_to_load)
    episodeName != null -> "$episodeLabel · $episodeName"
    else -> episodeLabel
}

/** Parsed back in the action callbacks; parameters can only carry primitives. */
internal fun parseEpisodeId(raw: String?): EpisodeId? = raw?.let { runCatching { EpisodeId.parse(it) }.getOrNull() }
