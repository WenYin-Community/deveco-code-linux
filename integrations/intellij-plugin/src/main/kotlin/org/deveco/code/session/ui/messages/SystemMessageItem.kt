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
import androidx.compose.ui.graphics.Color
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
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.interaction.InteractionState
import org.deveco.code.session.model.interaction.PermissionInteraction
import org.deveco.code.util.openProductSettings
import org.jetbrains.jewel.markdown.Markdown
import org.jetbrains.jewel.markdown.extensions.LocalMarkdownBlockRenderer
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val CreditWarningIconKey = PathIconKey("/icons/credit-warning.svg", DevEcoTheme::class.java)
private val CreditWarningLightIconKey = PathIconKey("/icons/credit-warning-light.svg", DevEcoTheme::class.java)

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

@Composable
internal fun CreditExhaustedItem(controller: SessionController?, cloudMessage: String? = null) {
    val description = cloudMessage ?: MyMessageBundle.message("session.error.creditExhausted.description")
    val descriptionLines = description.replace("\\n", "\n").split('\n')
    val isLightTheme = DevEcoTheme.panel.luminance() >= 0.5f
    val textColor = if (isLightTheme) Color(0xFF333333) else Color(0xFFF2F2F2)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Column(
            Modifier
                .widthIn(max = DevEcoTheme.userBubbleMaxWidth.dp)
                .wrapContentWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(if (isLightTheme) Color(0xFFFFFAEB) else Color(0xFF3D3223))
                .border(
                    1.dp,
                    if (isLightTheme) Color(0xFFFBE3B2) else Color(0xFF55472F),
                    RoundedCornerShape(10.dp),
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (isLightTheme) CreditWarningLightIconKey else CreditWarningIconKey,
                    null,
                    Modifier.size(16.dp),
                    tint = Color.Unspecified,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    MyMessageBundle.message("session.error.creditExhausted.title"),
                    color = textColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(8.dp))
            descriptionLines.forEach { line ->
                Text(
                    line,
                    color = textColor,
                    fontSize = 12.sp,
                    lineHeight = 20.sp,
                    softWrap = cloudMessage != null,
                    modifier = Modifier.padding(start = 24.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier.padding(start = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                CreditActionLink(MyMessageBundle.message("session.error.creditExhausted.viewBenefits"), isLightTheme) {
                    controller?.openAiBenefits()
                }
                CreditActionLink(MyMessageBundle.message("session.error.creditExhausted.configureModel"), isLightTheme) {
                    controller?.project?.openProductSettings("ai.coding.models")
                }
            }
        }
    }
}

@Composable
private fun CreditActionLink(label: String, isLightTheme: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clickable(onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand)
            .padding(vertical = 2.dp),
    ) {
        DisableSelection {
            Text(
                label,
                color = if (isLightTheme) Color(0xFF2470B2) else Color(0xFF6894ED),
                fontSize = 13.sp,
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
                Text(
                    item.title,
                    color = when (state) {
                        PermissionCardState.SUCCESS -> DevEcoTheme.green
                        PermissionCardState.DENIED -> DevEcoTheme.warning
                        else -> DevEcoTheme.foreground
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // Detail lines: permission ask targets (path/command/url) and always-allow
        // scope; monospace for asks, prose font for the success scope sentence.
        if (item.text.isNotBlank()) {
            if (item.title.isNotBlank()) Spacer(Modifier.height(6.dp))
            Text(
                item.text,
                color = if (state == PermissionCardState.SYSTEM) DevEcoTheme.foreground else muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Normal,
                fontFamily = if (state == PermissionCardState.REQUEST || state == PermissionCardState.WARNING || state == PermissionCardState.DENIED) {
                    FontFamily.Monospace
                } else {
                    FontFamily.Default
                },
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
