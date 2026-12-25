package com.codingpit.muviss.feature.search.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/** Test tag of the solid band behind the status bar and back control, present exactly while content runs under them. */
internal const val SCROLLED_TOP_BAR_TAG = "scrolledTopBar"

/** The back control's row below the status bar: its 12 dp margins around a 36 dp button. */
internal val BackRowHeight = 60.dp

/**
 * The band that the list's content scrolls under once an immersive screen has moved past its hero (#1221). It is the
 * counterpart of [ImmersiveStatusBar]: the status bar draws while artwork covers the bar and the band yields to it; the
 * band draws once the list has scrolled and no artwork reaches below the back control's row ([ImmersiveArtwork.bandShows]).
 * So the back control is never over text, an action row or a still that has no artwork behind it.
 *
 * At rest there is no band, so the unscrolled screen looks as it did. The band is the top app bar's scrolled colour, with
 * the status bar and the floating back control inside it. It fades in and out rather than snapping.
 *
 * The band also takes presses so the list beneath cannot be tapped or long-pressed through it (#1388, #1468); a drag still
 * reaches the list.
 *
 * [topInset] is the status-bar band, a parameter for the reason [ImmersiveStatusBar]'s is: Skiko reports zero insets, so
 * tests pass a synthetic one. A screen that sits below the band itself passes zero, and the band is then the back
 * control's row alone.
 */
@Composable
internal fun BoxScope.ScrolledTopBar(
    artwork: ImmersiveArtwork,
    topInset: Dp,
    modifier: Modifier = Modifier,
) {
    val rowPx = with(LocalDensity.current) { (topInset + BackRowHeight).toPx() }
    val up by remember(artwork, rowPx) { derivedStateOf { artwork.bandShows(rowPx) } }
    val visibleState = remember { MutableTransitionState(false) }
    visibleState.targetState = up
    // Read here, in composition, so the fade finishing recomposes this and the status bar hears it. Opaque only once it has faded
    // in: the status bar's icons wait for the band rather than following the scroll.
    val opaque = visibleState.targetState && visibleState.isIdle
    SideEffect { artwork.reportBandOpaque(opaque) }
    DisposableEffect(artwork) { onDispose { artwork.reportBandOpaque(false) } }
    AnimatedVisibility(
        visibleState = visibleState,
        modifier = modifier.align(Alignment.TopCenter).consumeBandPresses(),
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        // A plain Box, not a Surface: Surface installs a pointer-consuming input that swallows a drag starting on the band, so
        // the list beneath never scrolls from there (review of #1224). The Box takes no pointer input itself; the band's taps
        // are handled by the modifier on the AnimatedVisibility above (consumeBandPresses), which is where the sibling sharing
        // that lets a drag reach the list has to sit (#1388).
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(topInset + BackRowHeight)
                .shadow(2.dp)
                // Material's scrolled top-app-bar container, so the band reads as the app's other top bars once content is under it.
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .testTag(SCROLLED_TOP_BAR_TAG),
        )
    }
}

/**
 * Takes a press on the band, so nothing beneath it is tapped (#1388) or long-pressed (#1468), and leaves drags alone. Only
 * the down is consumed. Moves are not, so a drag that starts on the band still reaches the list.
 *
 * Both of these are required:
 * - [sharePointerInputWithSiblings] is true, and the node sits on the AnimatedVisibility, not the Box inside it. With the
 *   node on the Box the drag test failed and the list received nothing; on the AnimatedVisibility the drag reaches the list.
 * - The consumption happens in the **Initial** pass. The likely reason, not separately verified: the Initial pass reaches
 *   the whole hit path before any Main handler runs, so the handlers beneath read the down as already consumed.
 */
private fun Modifier.consumeBandPresses(): Modifier = this then BandPressElement

private data object BandPressElement : ModifierNodeElement<BandPressNode>() {
    override fun create(): BandPressNode = BandPressNode()

    override fun update(node: BandPressNode) = Unit
}

private class BandPressNode :
    Modifier.Node(),
    PointerInputModifierNode {
    override fun sharePointerInputWithSiblings(): Boolean = true

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Initial) return
        pointerEvent.changes.forEach { if (it.pressed && !it.previousPressed) it.consume() }
    }

    override fun onCancelPointerInput() = Unit
}
