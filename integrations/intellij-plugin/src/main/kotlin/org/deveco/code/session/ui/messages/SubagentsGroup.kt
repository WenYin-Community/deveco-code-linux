package org.deveco.code.session.ui.messages

import androidx.compose.foundation.background
import org.deveco.code.util.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.agentclientprotocol.model.ToolCallStatus
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.ui.ProvideSessionFindItem
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.completionTitleKey
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.subagentTitleKey
import org.deveco.code.session.ui.selection.turnSummaryKey
import org.deveco.code.session.model.SESSION_FIND_SUBAGENT_RUN
import org.deveco.code.session.model.SESSION_FIND_SUBAGENT_COMPLETION_RUN
import org.deveco.code.session.model.sessionFindIndexedRun
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.status
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

/**
 * Lifecycle state of one subagent (THINK) card: created but not dispatched to
 * the child yet, running since the child session linked up, or terminal. A
 * failure before the child link ever appeared is a creation failure; anything
 * not explicitly pending/in-progress/failed counts as completed, matching the
 * rest of the tool rendering.
 */
internal enum class SubagentState { CREATING, RUNNING, COMPLETED, FAILED, CREATE_FAILED }

internal fun subagentStateOf(item: ConversationItem, childLinked: Boolean): SubagentState =
    when (item.toolCall()?.status()) {
        ToolCallStatus.PENDING -> SubagentState.CREATING
        ToolCallStatus.IN_PROGRESS -> if (childLinked) SubagentState.RUNNING else SubagentState.CREATING
        ToolCallStatus.FAILED -> if (childLinked) SubagentState.FAILED else SubagentState.CREATE_FAILED
        else -> SubagentState.COMPLETED
    }

internal fun isSubagentFailure(state: SubagentState): Boolean =
    state == SubagentState.FAILED || state == SubagentState.CREATE_FAILED

/** True when every coordinated subagent reached a terminal state (all results returned). */
internal fun allSubagentsSettled(states: List<SubagentState>): Boolean =
    states.isNotEmpty() && states.all { it == SubagentState.COMPLETED || isSubagentFailure(it) }

/** Summary stack model: the avatar ordinals shown (all of them up to three) and whether an ellipsis chip stands for the rest. */
internal fun summaryChips(ordinals: List<Int>): Pair<List<Int>, Boolean> =
    ordinals.take(3) to (ordinals.size > 3)

// Fixed shuffled cycle: ordinal i draws AVATAR_ORDER[i mod 8], so every run of
// eight consecutive subagents covers all eight avatars once and no icon repeats
// inside any sliding window of eight.
private val AVATAR_ORDER = listOf(4, 7, 2, 8, 1, 5, 3, 6)

internal fun avatarKeyForOrdinal(ordinal: Int): String =
    "subagent-avatar-${AVATAR_ORDER[ordinal.mod(AVATAR_ORDER.size)]}"

internal fun subagentCountText(count: Int): String =
    if (count == 1) {
        MyMessageBundle.message("subagents.coordinated.count.one")
    } else {
        MyMessageBundle.message("subagents.coordinated.count", count)
    }

@Composable
internal fun SubagentAvatar(ordinal: Int, modifier: Modifier = Modifier) {
    Icon(
        key = DevEcoIcons.iconKey(avatarKeyForOrdinal(ordinal)),
        contentDescription = null,
        modifier = modifier.size(16.dp),
    )
}

/** Seconds-precision elapsed wall clock in `1h15m58s` form; zero lead segments drop. */
internal fun formatSubagentElapsed(millis: Long): String {
    val total = (millis / 1000).coerceAtLeast(0)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return buildString {
        if (hours > 0) append("${hours}h")
        if (hours > 0 || minutes > 0) append("${minutes}m")
        append("${seconds}s")
    }
}

/**
 * Whole-second ticker while [active]: recomposes the caller once per second so
 * running rows can age their elapsed time; idle costs nothing.
 */
@Composable
internal fun rememberSecondTicker(active: Boolean): Long {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    return now
}

/** Task description of a THINK card, else its text (mirrors the details tab title). */
internal fun subagentCardTitle(item: ConversationItem): String =
    (item as? ToolItem)
        ?.rawInput()
        ?.let { it as? JsonObject }
        ?.get("description")
        ?.jsonPrimitive
        ?.contentOrNull
        ?.takeIf { it.isNotBlank() }
        ?: item.text.takeIf { it.isNotBlank() }
        ?: MyMessageBundle.message("session.tool.call")

internal fun stateMessageKey(state: SubagentState): String = when (state) {
    SubagentState.CREATING -> "subagents.state.creating"
    SubagentState.RUNNING -> "subagents.state.running"
    SubagentState.COMPLETED -> "subagents.state.completed"
    SubagentState.FAILED -> "subagents.state.failed"
    SubagentState.CREATE_FAILED -> "subagents.state.create.failed"
}

/**
 * Muted status word of a row plus its trailing suffix: the live timer while
 * running, "result returned" once completed. Every state stays muted by design;
 * [color] lets a hovered row lift its whole text to the foreground.
 */
@Composable
internal fun SubagentStateTexts(
    state: SubagentState,
    elapsed: String?,
    color: Color = DevEcoTheme.muted,
    fontSize: Float = DevEcoTheme.loadingTextSize,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            MyMessageBundle.message(stateMessageKey(state)),
            color = color,
            fontSize = fontSize.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val suffix = when (state) {
            SubagentState.RUNNING -> elapsed
            SubagentState.COMPLETED -> MyMessageBundle.message("subagents.result.returned")
            SubagentState.CREATING -> null
            SubagentState.FAILED -> null
            SubagentState.CREATE_FAILED -> null
        }
        if (suffix != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                suffix,
                color = color,
                fontSize = fontSize.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Collapsible block over a run of subagent (THINK) cards: an "coordinated N
 * subagents" header, collapsed by default and toggled only by hand, and one
 * avatar+title+status row per subagent while expanded.
 */
@Composable
internal fun SubagentsGroup(
    members: List<ConversationItem>,
    expandedTools: MutableMap<String, Boolean>,
    onToggle: (Boolean) -> Unit,
    onOpenDetails: (ConversationItem) -> Unit,
    stateOf: (ConversationItem) -> SubagentState,
    ordinalOf: (ConversationItem) -> Int,
    startedAt: (ConversationItem) -> Long,
) {
    val groupKey = "subagents:${members.first().id}"
    val expanded = expandedTools[groupKey] ?: false
    val now = rememberSecondTicker(members.any { stateOf(it) == SubagentState.RUNNING })

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                // Scroll-agnostic by design: the caller wraps the toggle in its
                // preserveScroll protocol so follow-tail never jumps the viewport.
                .clickable { onToggle(!expanded) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                key = if (expanded) AllIconsKeys.General.ChevronDown else AllIconsKeys.General.ChevronRight,
                contentDescription = MyMessageBundle.message(
                    if (expanded) "subagents.toggle.collapse" else "subagents.toggle.expand",
                ),
                modifier = Modifier.size(12.dp),
            )
            Spacer(Modifier.width(7.dp))
            // Same typography as the tool row titles: muted, 13sp, regular weight.
            Text(
                MyMessageBundle.message("subagents.coordinated"),
                color = DevEcoTheme.muted,
                fontSize = DevEcoTheme.toolLabelSize.sp,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                subagentCountText(members.size),
                color = DevEcoTheme.muted,
                fontSize = DevEcoTheme.toolLabelSize.sp,
            )
        }
        if (expanded) {
            // Design: 8dp from the header to the first row, 12dp of clear air
            // between rows (8 spacer + 2dp row insets on each side).
            Spacer(Modifier.height(6.dp))
            Column(Modifier.fillMaxWidth()) {
                members.forEachIndexed { index, member ->
                    if (index > 0) Spacer(Modifier.height(8.dp))
                    SubagentRow(
                        member,
                        onOpenDetails,
                        stateOf,
                        ordinalOf(member),
                        startedAt,
                        now,
                        runKey = sessionFindIndexedRun(SESSION_FIND_SUBAGENT_RUN, index),
                    )
                }
            }
        }
    }
}

/**
 * One subagent row: avatar, title and muted status. Hovering lifts the whole
 * row text to the foreground (no background band) and reveals the expand
 * chevron 4dp after the status; the running row carries no animation — the
 * ticking timer alone shows progress.
 */
@Composable
internal fun SubagentRow(
    item: ConversationItem,
    onClick: (ConversationItem) -> Unit,
    stateOf: (ConversationItem) -> SubagentState,
    ordinal: Int,
    startedAt: (ConversationItem) -> Long,
    now: Long,
    runKey: String = SESSION_FIND_SUBAGENT_RUN,
) {
    val state = stateOf(item)
    var hovered by remember { mutableStateOf(false) }
    val dragActive = LocalSelectionDragActive.current
    val textColor = if (hovered && !dragActive) DevEcoTheme.foreground else DevEcoTheme.muted
    val title = subagentCardTitle(item)
    val titleLayout = rememberFindHitLayout()
    Row(
        Modifier.fillMaxWidth()
            .hoverable { hovered = it }
            .clickable { onClick(item) }
            .padding(start = 20.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SubagentAvatar(ordinal)
        Spacer(Modifier.width(8.dp))
        Text(
            findHighlightedText(title, runKey),
            color = textColor,
            fontSize = DevEcoTheme.toolLabelSize.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { titleLayout.value = it },
            modifier = Modifier.weight(1f, fill = false)
                // End-ellipsis label: identity over the full logical title, never the painted `…`.
                .selectionIdentityBlock(subagentTitleKey(item.id), titleLayout, title)
                .findHitReveal(runKey),
        )
        Spacer(Modifier.width(12.dp))
        SubagentStateTexts(
            state,
            elapsed = if (state == SubagentState.RUNNING) {
                formatSubagentElapsed(now - startedAt(item))
            } else {
                null
            },
            color = textColor,
        )
        // Hover-only expand affordance: sits 4dp after the status, no background.
        if (hovered && !dragActive) {
            Spacer(Modifier.width(4.dp))
            Icon(
                key = AllIconsKeys.General.ChevronRight,
                contentDescription = MyMessageBundle.message("session.subagent.details.open"),
                modifier = Modifier.size(12.dp),
                tint = DevEcoTheme.muted,
            )
        }
    }
}

/**
 * Clickable full-width card of a completed subagent, streamed at the position
 * the child finished; opens its details transcript.
 */
@Composable
internal fun SubagentCompletionCard(
    item: ConversationItem,
    ordinal: Int,
    onClick: (ConversationItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    var hovered by remember { mutableStateOf(false) }
    val dragActive = LocalSelectionDragActive.current
    val title = subagentCardTitle(item)
    val titleLayout = rememberFindHitLayout()
    ProvideSessionFindItem(item.id) {
        Row(
            modifier
            .fillMaxWidth()
            // Design: 40dp tall (8+24+8), 4dp corners, 12dp side insets, 8dp gaps,
            // 16dp chevron centered at the right edge.
            .clip(RoundedCornerShape(4.dp))
            .background(DevEcoTheme.userBubbleBg)
            // Hover lift identical to the composer's running banner.
            .then(
                if (hovered && !dragActive) Modifier.background(DevEcoTheme.muted.copy(alpha = 0.08f)) else Modifier,
            )
            .hoverable { hovered = it }
            .clickable { onClick(item) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SubagentAvatar(ordinal)
            Spacer(Modifier.width(8.dp))
            // Inner weighted row keeps the status 6dp after the title (design) while
            // the outer weight absorbs all free width, pinning the chevron to the
            // right edge; the title's own fill=false weight caps and ellipsizes a
            // long title before it can squeeze the status out.
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    findHighlightedText(title, SESSION_FIND_SUBAGENT_COMPLETION_RUN),
                    color = DevEcoTheme.foreground,
                    fontSize = DevEcoTheme.toolLabelSize.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { titleLayout.value = it },
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .selectionIdentityBlock(completionTitleKey(item.id), titleLayout, title)
                        .findHitReveal(SESSION_FIND_SUBAGENT_COMPLETION_RUN),
                )
                Spacer(Modifier.width(6.dp))
                SubagentStateTexts(
                    SubagentState.COMPLETED,
                    elapsed = null,
                    fontSize = DevEcoTheme.toolLabelSize,
                )
            }
            Icon(
                key = AllIconsKeys.General.ChevronRight,
                contentDescription = MyMessageBundle.message("session.subagent.details.open"),
                modifier = Modifier.size(16.dp),
                tint = DevEcoTheme.muted,
            )
        }
    }
}

/**
 * End-of-turn coordination summary: overlapping avatar chips (three plus an
 * ellipsis chip beyond that), the coordinated count and a chevron into the
 * subagent list pane. Rendered once every subagent of the turn has settled.
 */
@Composable
internal fun SubagentSummaryRow(
    ordinals: List<Int>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selectionAnchorId: String? = null,
) {
    val (chips, showsEllipsis) = summaryChips(ordinals)
    var hovered by remember { mutableStateOf(false) }
    val dragActive = LocalSelectionDragActive.current
    // Same bundle keys/formats the SessionScreen summaryCountTextOf glue feeds the projection.
    val countText = subagentCountText(ordinals.size)
    val countLayout = rememberFindHitLayout()
    Row(
        modifier
            .hoverable { hovered = it }
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 24dp chips on a 16dp pitch overlap by 8dp; the left chip stays on top.
        Row(horizontalArrangement = Arrangement.spacedBy((-8).dp)) {
            chips.forEachIndexed { index, ordinal ->
                Box(
                    Modifier
                        .size(24.dp)
                        .zIndex((chips.size + 1 - index).toFloat())
                        .clip(CircleShape)
                        .background(DevEcoTheme.subagentAvatarChipBg),
                    contentAlignment = Alignment.Center,
                ) {
                    SubagentAvatar(ordinal)
                }
            }
            if (showsEllipsis) {
                Box(
                    Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(DevEcoTheme.subagentAvatarChipBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("…", color = DevEcoTheme.muted, fontSize = 12.sp)
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            countText,
            color = if (hovered && !dragActive) DevEcoTheme.foreground else DevEcoTheme.muted,
            fontSize = DevEcoTheme.toolLabelSize.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { countLayout.value = it },
            modifier = Modifier.selectionIdentityBlock(selectionAnchorId?.let(::turnSummaryKey), countLayout, countText),
        )
        Spacer(Modifier.width(8.dp))
        Icon(
            key = AllIconsKeys.General.ChevronRight,
            contentDescription = MyMessageBundle.message("session.subagent.details.open"),
            modifier = Modifier.size(16.dp),
            tint = if (hovered && !dragActive) DevEcoTheme.foreground else DevEcoTheme.muted,
        )
    }
}

/**
 * Group index each completed subagent's card renders after: the card sits where
 * the child finished in the stream, i.e. after the last group that started at or
 * before the completion stamp (completions ordered oldest-first within a slot).
 */
internal fun completionBannerSlots(
    groups: List<MessageGroup>,
    completed: List<Pair<ConversationItem, Long>>,
): Map<Int, List<ConversationItem>> {
    if (groups.isEmpty() || completed.isEmpty()) return emptyMap()
    val starts = groups.map { it.parent.createdAt }
    return completed.sortedBy { it.second }
        .groupBy { (_, completedAt) -> starts.indexOfLast { it <= completedAt }.coerceAtLeast(0) }
        .mapValues { (_, stamped) -> stamped.map { it.first } }
}

internal object SubagentCompletionSpacing {
    const val AFTER_TEXT = 24
    const val AFTER_MODULE = 12
    const val BETWEEN_CARDS = 8
    const val AFTER_LAST_CARD = 14
}

internal fun completionBannerFirstTop(parent: ConversationItem): Int =
    if (parent is ConversationItem.Assistant.Text || parent is ConversationItem.User) {
        SubagentCompletionSpacing.AFTER_TEXT
    } else {
        SubagentCompletionSpacing.AFTER_MODULE
    }

internal data class CompletionCardSpacing(val top: Int, val bottom: Int)

/**
 * Completion cards within one rendering slot sequence are adjacent, even when
 * they come from different groups (for example after a folded activity batch).
 * Use one between-card gap for the whole sequence instead of restarting the
 * first/last padding at every group boundary.
 */
internal fun completionCardSpacings(
    completionBanners: Map<Int, List<ConversationItem>>,
    groupIndices: List<Int>,
    firstTop: Int,
): Map<Pair<Int, Int>, CompletionCardSpacing> {
    val cards = groupIndices.flatMap { groupIndex ->
        completionBanners[groupIndex].orEmpty().mapIndexed { bannerIndex, _ ->
            groupIndex to bannerIndex
        }
    }
    return cards.mapIndexed { position, key ->
        key to CompletionCardSpacing(
            top = if (position == 0) firstTop else SubagentCompletionSpacing.BETWEEN_CARDS,
            bottom = if (position == cards.lastIndex) SubagentCompletionSpacing.AFTER_LAST_CARD else 0,
        )
    }.toMap()
}
