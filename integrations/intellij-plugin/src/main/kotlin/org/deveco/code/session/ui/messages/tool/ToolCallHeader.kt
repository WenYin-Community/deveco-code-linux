package org.deveco.code.session.ui.messages.tool

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import org.deveco.code.util.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentclientprotocol.model.ToolCallStatus
import kotlinx.coroutines.delay
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.ui.addFindHighlights
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.LocalSessionFindState
import org.deveco.code.session.ui.LocalSessionFindItemId
import org.deveco.code.session.model.SESSION_FIND_TOOL_DETAIL_RUN
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

internal enum class ToolCallState {
    RUNNING,
    COMPLETED,
    FAILED,
}

internal fun ToolItem.toolCallState(): ToolCallState = when (status()) {
    ToolCallStatus.PENDING, ToolCallStatus.IN_PROGRESS -> ToolCallState.RUNNING
    ToolCallStatus.FAILED -> ToolCallState.FAILED
    ToolCallStatus.COMPLETED, null -> ToolCallState.COMPLETED
}

@Composable
internal fun ToolCallExpander(
    expanded: Boolean,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(durationMillis = 150),
        label = "expanderChevronRotation",
    )
    Icon(
        key = AllIconsKeys.General.ChevronRight,
        contentDescription = contentDescription,
        modifier = modifier.graphicsLayer { rotationZ = rotation },
    )
}

@Composable
internal fun ToolCallStatusLabel(
    itemId: String,
    state: ToolCallState,
    runningLabel: (String) -> String,
    completedLabel: String,
    failedLabel: String,
    detail: String?,
    modifier: Modifier,
    maxLines: Int = 1,
    style: TextStyle? = null,
    onOpenSubagentDetails: (() -> Unit)? = null,
    detailFindRunKey: String? = null,
) {
    ToolCallHeaderRow(
        itemId = itemId,
        state = state,
        runningLabel = runningLabel,
        completedLabel = completedLabel,
        failedLabel = failedLabel,
        detail = detail,
        modifier = modifier,
        maxLines = maxLines,
        style = style,
        onOpenSubagentDetails = onOpenSubagentDetails,
        detailFindRunKey = detailFindRunKey,
    )
}

@Composable
private fun ToolCallHeaderRow(
    itemId: String,
    state: ToolCallState,
    runningLabel: (String) -> String,
    completedLabel: String,
    failedLabel: String,
    detail: String?,
    modifier: Modifier,
    maxLines: Int = 1,
    style: TextStyle? = null,
    onOpenSubagentDetails: (() -> Unit)? = null,
    detailFindRunKey: String? = null,
) {
    androidx.compose.foundation.layout.Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolCallStatusText(
            itemId = itemId,
            state = state,
            runningLabel = runningLabel,
            completedLabel = completedLabel,
            failedLabel = failedLabel,
            detail = detail,
            maxLines = maxLines,
            style = style,
            modifier = Modifier.weight(1f),
            detailFindRunKey = detailFindRunKey,
        )
        if (onOpenSubagentDetails != null) {
            var detailsHovered by remember { mutableStateOf(false) }
            Box(
                Modifier
                    .size(18.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .selectionExclusion()
                    .clickable(onClick = onOpenSubagentDetails)
                    .hoverable { detailsHovered = it }
                    .background(if (detailsHovered) DevEcoTheme.muted.copy(alpha = 0.12f) else Color.Transparent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    key = DevEcoIcons.iconKey("expand"),
                    contentDescription = MyMessageBundle.message("session.subagent.details.open"),
                    modifier = Modifier.size(12.dp),
                    tint = DevEcoTheme.muted,
                )
            }
        }
    }
}

@Composable
internal fun ToolCallTypeIcon(
    icon: ToolCallIcon,
    modifier: Modifier = Modifier,
) {
    Icon(
        key = icon.key,
        contentDescription = null,
        modifier = modifier.size(14.dp),
        tint = DevEcoTheme.muted,
    )
}

@Composable
internal fun ToolCallStatusText(
    itemId: String,
    state: ToolCallState,
    runningLabel: (String) -> String,
    completedLabel: String,
    failedLabel: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    maxLines: Int = 1,
    style: TextStyle? = null,
    detailFindRunKey: String? = null,
) {
    val dots = rememberRunningDots(itemId, state == ToolCallState.RUNNING)
    val findState = LocalSessionFindState.current
    val findItemId = LocalSessionFindItemId.current
    val runKey = detailFindRunKey ?: SESSION_FIND_TOOL_DETAIL_RUN
    Text(
        buildAnnotatedString {
            when (state) {
                ToolCallState.RUNNING -> {
                    append(runningLabel(".".repeat(dots)))
                    withStyle(SpanStyle(color = Color.Transparent)) {
                        append(".".repeat(3 - dots))
                    }
                }

                ToolCallState.COMPLETED -> append(completedLabel)
                ToolCallState.FAILED -> append(failedLabel)
            }
            detail?.takeIf { it.isNotBlank() }?.let { text ->
                append(" ")
                val base = length
                append(text)
                addFindHighlights(text, findState, findItemId, runKey, base)
            }
        },
        style = style ?: toolCallStatusStyle(),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.findHitReveal(runKey),
    )
}

@Composable
private fun rememberRunningDots(itemId: String, running: Boolean): Int {
    var dots by remember(itemId, running) {
        mutableIntStateOf(if (running) 1 else 3)
    }
    LaunchedEffect(itemId, running) {
        if (!running) return@LaunchedEffect
        while (true) {
            delay(1000)
            dots = dots % 3 + 1
        }
    }
    return dots
}

@Composable
internal fun toolCallStatusStyle(): TextStyle = TextStyle(
    color = DevEcoTheme.muted,
    fontSize = DevEcoTheme.toolLabelSize.sp,
    lineHeight = 18.sp,
)
