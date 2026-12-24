package org.deveco.code.session.ui.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset

/**
 * In-window overlay slot for the composer completion popups (slash/mention).
 *
 * The popups used to live in JBPopup windows hosting a second ComposePanel; on
 * Windows that second top-level Skia window captures the AWT input method
 * context, so IME preedit/commit events stop reaching the composer field while
 * a popup is open (pinyin candidates never land). Drawing the popup inside the
 * same ComposePanel keeps one input method client for the whole window.
 *
 * Outside-press dismissal is handled by [composerPopupOutsidePressModifier] on
 * the panel root Box (Initial pass), NOT by a fullscreen sibling catcher — a
 * fullscreen sibling with pointerInput would stop Compose hit testing from
 * reaching content() below, killing wheel scroll and hover on the conversation
 * list while a popup is open.
 */
internal class ComposerPopupOverlayState {
    var placement by mutableStateOf<ComposerPopupPlacement?>(null)

    /** Card bounds in panel-root coordinates (Compose px), updated after layout. */
    var cardBounds by mutableStateOf(Rect.Zero)
}

internal class ComposerPopupPlacement(
    val leftPx: Int,
    val topPx: Int,
    val content: @Composable () -> Unit,
    val onOutsidePress: () -> Unit,
)

internal val LocalComposerPopupOverlay = staticCompositionLocalOf<ComposerPopupOverlayState?> { null }

/** Width usable by the popup content right of its left offset; [Dp.Unspecified] means unconstrained. */
internal val LocalComposerPopupMaxWidth = staticCompositionLocalOf { Dp.Unspecified }

/**
 * Modifier for the panel root Box: intercepts presses outside the popup card on
 * the Initial pass (before children see them) and dismisses. Scrolls and hovers
 * are never intercepted, so the conversation list below stays fully interactive
 * while a popup is open.
 */
internal fun composerPopupOutsidePressModifier(state: ComposerPopupOverlayState): Modifier =
    Modifier.pointerInput(state) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val placement = state.placement ?: continue
                // Only fresh press-downs dismiss. Drag moves keep pressed=true,
                // and the Initial pass runs before any child can consume, so a
                // drag that started inside the card (e.g. its scrollbar) would
                // close the popup the moment the pointer crossed the bounds.
                // JBPopup's cancelOnClickOutside reacted to presses, not drags.
                val down = event.changes.firstOrNull {
                    !it.isConsumed && it.pressed && !it.previousPressed
                } ?: continue
                if (!state.cardBounds.contains(down.position)) {
                    event.changes.forEach { it.consume() }
                    placement.onOutsidePress()
                }
            }
        }
    }

@Composable
internal fun ComposerPopupOverlayHost() {
    val state = LocalComposerPopupOverlay.current ?: return
    val placement = state.placement ?: return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // The card sits leftPx right of the panel's left edge, so a row as wide
        // as the full panel maxWidth would clip against the panel edge; provide
        // only the width actually usable right of the offset.
        CompositionLocalProvider(
            LocalComposerPopupMaxWidth provides maxWidth - with(LocalDensity.current) { placement.leftPx.toDp() },
        ) {
            Box(
                Modifier
                    .offset { IntOffset(placement.leftPx, placement.topPx) }
                    .onGloballyPositioned { state.cardBounds = it.boundsInRoot() }
                    // Swallow presses that land on the card's non-interactive
                    // area so they do not fall through to content() below.
                    .pointerInput(placement) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Main)
                                event.changes.forEach { change ->
                                    if (!change.isConsumed) change.consume()
                                }
                            }
                        }
                    },
            ) { placement.content() }
        }
    }
}
