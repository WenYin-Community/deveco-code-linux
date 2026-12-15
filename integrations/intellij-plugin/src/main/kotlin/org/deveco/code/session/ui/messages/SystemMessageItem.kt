package org.deveco.code.session.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import org.deveco.code.util.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.interaction.InteractionState
import org.deveco.code.session.model.interaction.PermissionInteraction
import org.deveco.code.session.model.SESSION_FIND_SYSTEM_TEXT_RUN
import org.deveco.code.session.model.SESSION_FIND_SYSTEM_TITLE_RUN
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val CreditNoticeIconKey = PathIconKey("/icons/credit-notice.svg", DevEcoTheme::class.java)
private val CreditNoticeLightIconKey = PathIconKey("/icons/credit-notice-light.svg", DevEcoTheme::class.java)

/**
 * Permission card state.
 */
internal enum class PermissionCardState {
    /** Permission request - blue card with info icon */
    REQUEST,
    /** Sensitive permission request - yellow card with warning icon */
    WARNING,
    /** Authorization success - green card with checkmark icon */
    SUCCESS,
    /** Permission denied - orange/yellow card with warning icon */
    DENIED,
    /** Regular system message */
    SYSTEM,
}

private fun creditExhaustionText(cloudMessage: String?): String = cloudMessage
    ?.replace("\\n", "\n")
    ?.takeIf { it.isNotBlank() }
    ?: MyMessageBundle.message("session.error.creditExhausted.description")

@Composable
internal fun CreditExhaustedDivider(cloudMessage: String?, muted: Color) {
    val message = creditExhaustionText(cloudMessage)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val line = Modifier.weight(1f).height(1.dp).background(muted.copy(alpha = 0.35f))
        Box(line)
        Text(
            message,
            color = muted,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            softWrap = true,
        )
        Box(line)
    }
}

@Composable
internal fun CreditExhaustedBanner(
    cloudMessage: String?,
    onViewBenefits: () -> Unit,
    onConfigureModel: () -> Unit,
) {
    val isLightTheme = DevEcoTheme.panel.luminance() >= 0.5f
    val background = if (isLightTheme) Color(0xFFFFFAEB) else Color(0xFF3D3223)
    val border = if (isLightTheme) Color(0xFFFBE3B2) else Color(0xFF5D4C33)
    val textColor = if (isLightTheme) Color(0xFF333333) else Color(0xFFDFE1E6)
    val shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)
    val message = creditExhaustionText(cloudMessage)
    // Keep the banner edges on the straight part of the 20.dp composer card corners.
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp)
                .clip(shape)
                .background(background)
                .creditBannerBorder(border)
                .padding(start = 14.dp, top = 14.dp, end = 12.dp, bottom = 14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                if (isLightTheme) CreditNoticeLightIconKey else CreditNoticeIconKey,
                null,
                Modifier.size(15.dp),
                tint = Color.Unspecified,
            )
            Spacer(Modifier.width(7.dp))
            Text(
                message,
                color = textColor,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(16.dp))
            CreditActionLink(
                MyMessageBundle.message("session.error.creditExhausted.viewBenefits"),
                isLightTheme,
                onViewBenefits,
            )
            Spacer(Modifier.width(16.dp))
            CreditActionLink(
                MyMessageBundle.message("session.error.creditExhausted.configureModel"),
                isLightTheme,
                onConfigureModel,
            )
        }
    }
}

private fun Modifier.creditBannerBorder(color: Color): Modifier = drawBehind {
    val strokeWidth = 1.dp.toPx()
    val cornerRadius = 8.dp.toPx()
    val inset = strokeWidth / 2
    val path = Path().apply {
        moveTo(inset, size.height)
        lineTo(inset, inset + cornerRadius)
        arcTo(
            Rect(inset, inset, inset + cornerRadius * 2, inset + cornerRadius * 2),
            startAngleDegrees = 180f,
            sweepAngleDegrees = 90f,
            forceMoveTo = false,
        )
        lineTo(size.width - inset - cornerRadius, inset)
        arcTo(
            Rect(
                size.width - inset - cornerRadius * 2,
                inset,
                size.width - inset,
                inset + cornerRadius * 2,
            ),
            startAngleDegrees = 270f,
            sweepAngleDegrees = 90f,
            forceMoveTo = false,
        )
        lineTo(size.width - inset, size.height)
    }
    drawPath(path, color, style = Stroke(width = strokeWidth))
}

@Composable
private fun CreditActionLink(label: String, isLightTheme: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clickable(onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand)
            .heightIn(min = 20.dp),
    ) {
        DisableSelection {
            Text(
                label,
                color = if (isLightTheme) Color(0xFF315FBD) else Color(0xFF6B9BFA),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun SystemItem(
    item: ConversationItem.System,
    card: Color,
    muted: Color,
    permission: PermissionInteraction?,
    onPermissionSelected: (String) -> Unit,
) {
    val pendingOptions = permission
        ?.takeIf { it.state == InteractionState.PENDING }
        ?.options
        .orEmpty()

    // Determine card state
    val state = when {
        permission?.state == InteractionState.REJECTED -> PermissionCardState.DENIED
        pendingOptions.isNotEmpty() -> {
            // Check if this is a sensitive permission request (contains warning keywords)
            val haystack = item.text
            if (haystack.contains("上传", ignoreCase = true) ||
                haystack.contains("服务器", ignoreCase = true) ||
                haystack.contains("网络", ignoreCase = true)
            ) {
                PermissionCardState.WARNING
            } else {
                PermissionCardState.REQUEST
            }
        }
        permission?.state == InteractionState.ACCEPTED -> PermissionCardState.SUCCESS
        else -> PermissionCardState.SYSTEM
    }

    // Get card colors based on state
    val (bgColor, borderColor, iconKey) = when (state) {
        PermissionCardState.REQUEST -> Triple(
            DevEcoTheme.permissionRequestBg,
            DevEcoTheme.permissionRequestBorder,
            DevEcoIcons.iconKey("migration-info"),
        )
        PermissionCardState.WARNING -> Triple(
            DevEcoTheme.permissionWarningBg,
            DevEcoTheme.permissionWarningBorder,
            AllIconsKeys.General.Warning,
        )
        PermissionCardState.SUCCESS -> Triple(
            DevEcoTheme.permissionSuccessBg,
            DevEcoTheme.permissionSuccessBorder,
            AllIconsKeys.General.InspectionsOK,
        )
        PermissionCardState.DENIED -> Triple(
            DevEcoTheme.permissionDeniedBg,
            DevEcoTheme.permissionDeniedBorder,
            AllIconsKeys.General.Warning,
        )
        PermissionCardState.SYSTEM -> Triple(card, Color.Transparent, null)
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(DevEcoTheme.systemCardRadius.dp))
            .background(bgColor)
            .then(
                if (borderColor != Color.Transparent) {
                    Modifier.border(1.dp, borderColor, RoundedCornerShape(DevEcoTheme.systemCardRadius.dp))
                } else {
                    Modifier
                }
            )
            .padding(
                horizontal = DevEcoTheme.systemCardPaddingH.dp,
                vertical = DevEcoTheme.systemCardPaddingV.dp,
            ),
    ) {
        // Title row with icon. File rollback notices intentionally pass a blank
        // title and render only their content.
        if (item.title.isNotBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (iconKey != null) {
                    Icon(
                        key = iconKey,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = when (state) {
                            PermissionCardState.REQUEST -> Color.Unspecified
                            PermissionCardState.WARNING -> DevEcoTheme.warning
                            PermissionCardState.SUCCESS -> DevEcoTheme.green
                            PermissionCardState.DENIED -> DevEcoTheme.warning
                            PermissionCardState.SYSTEM -> muted
                        },
                    )
                    Spacer(Modifier.width(6.dp))
                }
                val titleHitLayout = rememberFindHitLayout()
                Text(
                    findHighlightedText(item.title, SESSION_FIND_SYSTEM_TITLE_RUN),
                    color = when (state) {
                        PermissionCardState.SUCCESS -> DevEcoTheme.green
                        PermissionCardState.DENIED -> DevEcoTheme.warning
                        else -> DevEcoTheme.foreground
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    onTextLayout = { titleHitLayout.value = it },
                    modifier = Modifier.findHitReveal(SESSION_FIND_SYSTEM_TITLE_RUN, titleHitLayout),
                )
            }
        }

        // Detail lines: permission ask targets (path/command/url) and always-allow
        // scope; monospace for asks, prose font for the success scope sentence.
        if (item.text.isNotBlank()) {
            if (item.title.isNotBlank()) Spacer(Modifier.height(6.dp))
            val textHitLayout = rememberFindHitLayout()
            Text(
                findHighlightedText(item.text, SESSION_FIND_SYSTEM_TEXT_RUN),
                color = if (state == PermissionCardState.SYSTEM) DevEcoTheme.foreground else muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Normal,
                fontFamily = if (state == PermissionCardState.REQUEST || state == PermissionCardState.WARNING || state == PermissionCardState.DENIED) {
                    FontFamily.Monospace
                } else {
                    FontFamily.Default
                },
                onTextLayout = { textHitLayout.value = it },
                modifier = Modifier.findHitReveal(SESSION_FIND_SYSTEM_TEXT_RUN, textHitLayout),
            )
        }

        // Buttons (only for request/warning states)
        if (pendingOptions.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.padding(start = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                pendingOptions.forEach { choice ->
                    Box(
                        modifier = Modifier
                            .clickable { onPermissionSelected(choice.id) }
                            .pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        DisableSelection {
                            Text(
                                choice.label,
                                color = DevEcoTheme.linkAccent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
    }
}
