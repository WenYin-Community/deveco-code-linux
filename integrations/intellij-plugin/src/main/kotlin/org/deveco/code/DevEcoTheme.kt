package org.deveco.code

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.intellij.ui.JBColor
import kotlinx.coroutines.delay
import org.jetbrains.jewel.bridge.toComposeColor

object DevEcoTheme {
    val panel: Color get() = JBColor.namedColor("Panel.background", 0xF7F8FA).toComposeColor()
    val muted: Color get() = JBColor.namedColor("Label.infoForeground", 0x6C707E).toComposeColor()
    val controlIcon: Color get() = if (JBColor.isBright()) foreground else muted
    val accent: Color get() = JBColor.namedColor("Component.accentColor", 0x3574F0).toComposeColor()
    val foreground: Color get() = JBColor.namedColor("Label.foreground", 0xDFE1E5).toComposeColor()
    val hover: Color get() = JBColor.namedColor("List.hoverBackground", 0xEDF3FF).toComposeColor()
    val selectedBg: Color get() = JBColor.namedColor("List.selectionInactiveBackground", 0xDFE7F5).toComposeColor()
    val titleFg: Color get() = JBColor(0x6C707E, 0x555861).toComposeColor()
    val subtleOverlay: Color get() = JBColor(0xECEEF1, 0x343438).toComposeColor()
    val lightOverlay: Color get() = JBColor(0xDEE1E8, 0x3A3D44).toComposeColor()
    val mutedOverlay: Color get() = JBColor(0x6C707E, 0xABAFB6).toComposeColor()
    val cardFg: Color get() = JBColor(0x1E1F22, 0xFFFFFF).toComposeColor()
    val pressedAccent: Color get() = Color(0xFF317AF7)
    val green: Color get() = JBColor(0x2E7D32, 0x66BB6A).toComposeColor()
    val red: Color get() = JBColor(0xC62828, 0xEF5350).toComposeColor()
    val linkAccent: Color get() = JBColor.namedColor("Link.activeForeground", 0x5B8DEF).toComposeColor()
    // Inline markdown chips: code spans get a filled rounded chip on the panel
    // background, links a filled rounded chip too (drawn from text layout geometry
    val promptBookmark: Color get() = JBColor(0xC58A1D, 0xE0A94A).toComposeColor()
    // in MarkdownChipRenderer261.kt, mirrored as flat spans on the 243 line).
    val inlineCodeChipBg: Color get() = JBColor(0xDFE1E5, 0x393B40).toComposeColor()
    val inlineCodeBg: Color get() = JBColor(0xF1F2F4, 0x393B40).toComposeColor()
    val inlineCodeChipText: Color get() = JBColor(0x000000, 0xFFFFFF).toComposeColor()
    val linkChipBg: Color get() = JBColor(0xDCE4F0, 0x2B2E33).toComposeColor()
    val danger: Color get() = JBColor(0xE53935, 0xE57373).toComposeColor()
    val stopRed: Color get() = JBColor(0xD32F2F, 0xE5484D).toComposeColor()
    val warning: Color get() = JBColor(0xE65100, 0xE08C3A).toComposeColor()
    val inputBackground: Color get() = JBColor.namedColor("TextField.background", 0xFFFFFF).toComposeColor()
    val searchDialogSurface: JBColor get() = JBColor(0xFFFFFF, 0x1E1F22)
    val searchDialogBackground: Color get() = searchDialogSurface.toComposeColor()
    val searchDialogBorder: JBColor get() = JBColor(0xD3D7DE, 0x4B4F57)
    val searchInputBackground: Color get() = JBColor(0xF7F8FA, 0x2B2D30).toComposeColor()
    val searchHeaderSurface: JBColor get() = JBColor(0xF7F8FA, 0x2B2D30)
    val searchHeaderBorder: JBColor get() = JBColor(0xE3E5E8, 0x393B40)
    val searchSelectedRow: Color get() = JBColor(0xEBECF0, 0x393B40).toComposeColor()
    val searchSelectedForeground: Color get() = JBColor(0x1E1F22, 0xFFFFFF).toComposeColor()
    val searchHighlight: Color get() = JBColor(0xFFE7A3, 0x7F6F42).toComposeColor()
    val searchHighlightForeground: Color get() = JBColor(0x1E1F22, 0xFFFFFF).toComposeColor()
    // The hit the find bar currently sits on, so it reads as the active one
    // among the ordinary hits painted with searchHighlight.
    val searchHighlightActive: Color get() = JBColor(0xFFC062, 0xB5851F).toComposeColor()
    val popupBackground: Color get() = JBColor(0xF2F2F2, 0x2B2B2B).toComposeColor()
    val popupBorder: Color get() = JBColor(0x999999, 0x3C3C3C).toComposeColor()
    val sessionTooltipBackground: Color get() = JBColor(0xFFFFFF, 0x323338).toComposeColor()
    val sessionTooltipBorder: Color get() = JBColor(0xD3D7DE, 0x4B4F57).toComposeColor()
    val queuedPromptBackground: Color get() = JBColor(0xF3F9FD, 0x2B2B2B).toComposeColor()
    val queuedPromptBorder: Color get() = JBColor(0xD5E5F7, 0x3C3C3C).toComposeColor()
    val tooltipShadow: Color get() = JBColor(0x1B1F26, 0x000000).toComposeColor()
    val actionTooltipBackground: Color get() = JBColor(0xF5F5F5, 0x2B2B2B).toComposeColor()
    val actionTooltipForeground: Color get() = JBColor(0x1E1F22, 0xDFE1E5).toComposeColor()
    val dropdownSelected: Color get() = JBColor(0xE0E0E0, 0x3D3D3D).toComposeColor()
    val dropdownHover: Color get() = JBColor(0xE8E8E8, 0x353535).toComposeColor()
    val onAccent: Color get() = JBColor(0x1E1F22, 0xFFFFFF).toComposeColor()
    val disclaimerFg: Color get() = JBColor(0x999999, 0x999999).toComposeColor()
    val mutedGray: Color get() = JBColor(0x6C707E, 0xB0B0B0).toComposeColor()
    val attachmentNameFg: Color get() = JBColor(0x000000, 0xDFE1E6).toComposeColor()
    // JBColor(int, int) derives its has-alpha flag from the light value only, so an
    // alpha-bearing dark int (0x0DFFFFFF) would be flattened to opaque white; pass
    // explicit awt Colors to keep the dark chip translucent.
    val fileRefChipBg: Color get() = JBColor(java.awt.Color(0xEBECF0), java.awt.Color(0x0DFFFFFF, true)).toComposeColor()
    val mutedActionAlpha: Float get() = 0.7f
    val borderAlpha: Float get() = 0.38f
    val pressedAccentSoft: Color get() = pressedAccent.copy(alpha = 0.4f)
    val controlHoverBg: Color get() = subtleOverlay.copy(alpha = 0.65f)
    val selectedHoveredSessionBg: Color get() = JBColor(0xD4E2FF, 0x2E436E).toComposeColor()
    val selectedSessionBg: Color get() = JBColor(0xDFE1E5, 0x4E5157).toComposeColor()
    val hoveredSessionBg: Color get() = JBColor(0xEBECF0, 0x393B40).toComposeColor()
    val previewedFileBg: Color get() = JBColor(0xD4E2FF, 0x2B4A7E).toComposeColor()
    val previewedFileFg: Color get() = JBColor(0x1E1F22, 0xFFFFFF).toComposeColor()
    // Copy-button hover fill: same surface formula as the message attachment chips.
    val copyActionHoverBackground: Color get() = muted.copy(alpha = 0.12f)
    // Shared scrollbar thumb colors: message list and composer stay identical.
    val scrollbarThumb: Color get() = JBColor(0xD9D9D9, 0x48494B).toComposeColor()
    val scrollbarThumbHover: Color get() = JBColor(0x7B7C7D, 0x595A5C).toComposeColor()

    // Message-specific tokens
    val messageBackground: Color get() = JBColor.namedColor("Editor.background", 0xFFFFFF).toComposeColor()
    val userBubbleBg: Color get() = messageBackground
    val userBubbleRadius: Int get() = 10
    val userBubblePaddingH: Int get() = 14
    val userBubblePaddingV: Int get() = 10
    val userBubbleMaxWidth: Int get() = 544
    val messageActionIcon: Color get() = JBColor(0x6C707E, 0xCED0D6).toComposeColor()

    val agentMessageRadius: Int get() = 8
    val agentMessagePaddingV: Int get() = 4

    val toolOutputBg: Color get() = JBColor(0xF7F8FA, 0x27282C).toComposeColor()
    val toolOutputBorder: Color get() = JBColor(0x8B95A5, 0x6B7280).toComposeColor().copy(alpha = 0.4f)
    val toolOutputRadius: Int get() = 6
    val toolOutputPaddingH: Int get() = 12
    val toolOutputPaddingV: Int get() = 10

    val thoughtTextColor: Color get() = Color(0xFF6F737A)
    val treeLine: Color get() = muted.copy(alpha = 0.35f)
    val thoughtLabelSize: Float get() = 12f
    val thoughtIndent: Int get() = 20

    val toolLabelSize: Float get() = 12f
    val toolIndent: Int get() = 20

    val systemCardRadius: Int get() = 8
    val systemCardPaddingH: Int get() = 14
    val systemCardPaddingV: Int get() = 12

    // Permission card colors
    val permissionRequestBg: Color get() = JBColor(0xE8F0FE, 0x1A2744).toComposeColor()
    val permissionRequestBorder: Color get() = JBColor(0x5B8DEF, 0x5B8DEF).toComposeColor().copy(alpha = 0.3f)
    val permissionWarningBg: Color get() = JBColor(0xFFF8E1, 0x3D2E1A).toComposeColor()
    val permissionWarningBorder: Color get() = JBColor(0xE65100, 0xE08C3A).toComposeColor().copy(alpha = 0.3f)
    val permissionSuccessBg: Color get() = JBColor(0xE8F5E9, 0x1B2A1F).toComposeColor()
    val permissionSuccessBorder: Color get() = JBColor(0x4E9C5A, 0x3D6B4A).toComposeColor().copy(alpha = 0.3f)
    val permissionDeniedBg: Color get() = JBColor(0xFFF8E1, 0x3D2E1A).toComposeColor()
    val permissionDeniedBorder: Color get() = JBColor(0xE65100, 0xE08C3A).toComposeColor().copy(alpha = 0.3f)

    val messageSpacingTop: Int get() = 20
    val messageSpacingBottom: Int get() = 10
    val firstMessageTop: Int get() = 16
    // Gap between a user bubble and the assistant reply that follows it.
    val replyTopSpacing: Int get() = 42
    val messageHorizontalPadding: Int get() = 24

    // In-turn nodes (AGENT text, THOUGHT, TOOL) share one 12px rhythm at the top
    // level: a node group takes turnNodeTop on top and nodePadding at the bottom,
    // so two adjacent nodes end up 12px apart without an explicit gap row.
    // Children inside a group keep the tighter nodeGap + nodePadding rhythm.
    val turnNodeTop: Int get() = 10
    val nodePadding: Int get() = 2
    val nodeGap: Int get() = 4

    // Gap between an assistant message body and its action row.
    val actionRowGap: Int get() = 20

    val actionButtonSize: Int get() = 24
    val actionIconSize: Int get() = 16
    val actionButtonRadius: Int get() = 4
    val actionSpacing: Int get() = 4

    val loadingIndicatorSize: Int get() = 14
    val loadingIndicatorColor: Color get() = JBColor(0x6C707E, 0x66FFFFFF).toComposeColor()
    val loadingTextSize: Float get() = 12f

    val lineDiffAdded: Color get() = Color(0xFF4EC9B0)
    val lineDiffRemoved: Color get() = Color(0xFFF48771)

    // Subagent danger red: its only remaining use is the stop-all action of
    // the subagent list header; row states render muted text by design.
    val subagentFail: Color get() = JBColor(0xE84026, 0xD94838).toComposeColor()

    // Neutral circle behind each avatar chip of the end-of-turn summary stack.
    val subagentAvatarChipBg: Color get() = JBColor(0xE4E6EA, 0x393B3F).toComposeColor()

    // Tool-type-specific output styles
    val toolEditBg: Color get() = JBColor(0xF0F4EE, 0x1B2A1F).toComposeColor()
    val toolEditBorder: Color get() = JBColor(0x4E9C5A, 0x3D6B4A).toComposeColor().copy(alpha = 0.3f)
    val toolEditAddedLineBg: Color get() = JBColor(0xE6F4E6, 0x1E3320).toComposeColor()
    val toolEditRemovedLineBg: Color get() = JBColor(0xFCE8E8, 0x331E1E).toComposeColor()
    val toolExecBg: Color get() = JBColor(0xFEFEFE, 0x161719).toComposeColor()
    val toolExecFg: Color get() = JBColor(0x1E1F22, 0xD4D7DD).toComposeColor()
    val toolExecBorder: Color get() = JBColor(0x999999, 0x2A2C2F).toComposeColor()
    val toolSearchBg: Color get() = JBColor(0xF0F4FF, 0x1A2138).toComposeColor()
    val toolSearchBorder: Color get() = JBColor(0x5B8DEF, 0x5B8DEF).toComposeColor().copy(alpha = 0.25f)

    val codeBlockBg: Color get() = JBColor(0xF6F8FA, 0x323232).toComposeColor()
    val codeBlockBorder: Color get() = JBColor(0xD0D7DE, 0x3C3C3C).toComposeColor().copy(alpha = 0.4f)
    val codeTextColor: Color get() = JBColor.namedColor("Editor.foreground", 0x000000).toComposeColor()
    val toolReadBg: Color get() = JBColor(0xF7F8FA, 0x27282C).toComposeColor()
    val toolReadBorder: Color get() = JBColor(0x8B95A5, 0x6B7280).toComposeColor().copy(alpha = 0.25f)
    val toolMoveBg: Color get() = JBColor(0xF5F0FA, 0x241F33).toComposeColor()
    val toolMoveBorder: Color get() = JBColor(0x8B5CF6, 0x8B5CF6).toComposeColor().copy(alpha = 0.25f)
}

// Frame-stepped rotation, mirroring the platform AI chat spinners: a LaunchedEffect
// delay loop advances a discrete frame index, so the layer rotation changes only
// ~30 times per second in 15° steps and the Compose surface stays quiet between
// steps. The Swing-embedded renderer paints on the IntelliJ EDT, so a continuously
// interpolated animation (even via graphicsLayer) keeps the event queue busy and
// blocks IdeEventQueue.flushQueue from settling to open modals.
private const val SPINNER_CYCLE_MILLIS = 800L
private const val SPINNER_FRAMES = 24

@Composable
fun SmallSpinner(
    modifier: Modifier = Modifier.size(14.dp),
    size: Dp = 14.dp,
    color: Color = DevEcoTheme.loadingIndicatorColor,
) {
    val frame = remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(SPINNER_CYCLE_MILLIS / SPINNER_FRAMES)
            frame.intValue = (frame.intValue + 1) % SPINNER_FRAMES
        }
    }
    Canvas(modifier = modifier.size(size).graphicsLayer { rotationZ = frame.intValue * 360f / SPINNER_FRAMES }) {
        val canvasSize = this.size.width
        val center = androidx.compose.ui.geometry.Offset(canvasSize / 2f, canvasSize / 2f)
        val radius = canvasSize / 2f * 0.75f
        val strokeWidth = canvasSize * 0.15f
        drawArc(
            color = color,
            startAngle = 0f,
            sweepAngle = 270f,
            useCenter = false,
            topLeft = androidx.compose.ui.geometry.Offset(center.x - radius, center.y - radius),
            size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f),
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
        )
    }
}
