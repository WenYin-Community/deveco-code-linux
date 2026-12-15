package org.deveco.code.session.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import org.deveco.code.util.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.ui.JBColor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.SubagentStore
import org.deveco.code.session.model.ChildTranscript
import org.deveco.code.session.model.isSubagentRunning
import org.deveco.code.session.model.subagentChildId
import org.deveco.code.session.model.subagentDisplayState
import org.deveco.code.session.model.subagentListItems
import org.deveco.code.session.model.subagentOrdinal
import org.deveco.code.session.model.subagentStartedAt
import org.deveco.code.session.model.subagentTitle
import org.deveco.code.session.model.terminalTranscriptError
import org.deveco.code.session.model.transcriptEndedAt
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.ToolItem as ConversationToolItem
import org.deveco.code.session.model.conversation.TurnTerminalStatus
import org.deveco.code.session.model.conversation.conversationRows
import org.deveco.code.session.model.conversation.groupMessages
import org.deveco.code.session.model.conversation.turnFooterAnchors
import org.deveco.code.session.ui.messages.SubagentAvatar
import org.deveco.code.session.ui.messages.SubagentState
import org.deveco.code.session.ui.messages.SubagentStateTexts
import org.deveco.code.session.ui.messages.TurnFooter
import org.deveco.code.session.ui.messages.MessageTimeFormatter
import org.deveco.code.session.ui.messages.formatSubagentElapsed
import org.deveco.code.session.ui.messages.isSubagentFailure
import org.deveco.code.session.ui.messages.rememberSecondTicker
import org.deveco.code.session.ui.messages.stateMessageKey
import org.deveco.code.session.ui.messages.subagentCardTitle
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val PANE_HEADER_HEIGHT = 40.dp
private val CARD_RADIUS = 8.dp
private val CARD_PADDING_H = 8.dp
private val CARD_PADDING_V = 8.dp
private val ROW_TITLE_HEIGHT = 16.dp
private val ROW_STATUS_HEIGHT = 16.dp
private val ROW_MODEL_HEIGHT = 20.dp
private val ACTION_BUTTON_HEIGHT = 24.dp
private val GAP_TITLE_STATUS = 4.dp
private val GAP_STATUS_ACTION = 12.dp
private val GAP_BETWEEN_CARDS = 12.dp
private val GAP_SECTION_HEADER_CARDS = 12.dp

internal val PANEL_MIN_WIDTH = 240.dp
private val GAP_BETWEEN_SECTIONS = 16.dp
private val TEXT_INDENT = 24.dp
private const val SUBAGENT_TRANSCRIPT_POLL_MS = 3_000L

private val panelSeparator: Color
    get() = JBColor.namedColor("Group.separatorColor", 0xD0D7DE).toComposeColor()
private val actionButtonBorder: Color
    get() = JBColor(0xC9CCD3, 0x46484E).toComposeColor()

/**
 * Subagent view hosted by an extension-panel tab: the tab's persisted identity
 * picks the content — no child session id renders the list, an id renders that
 * child's transcript. Navigation swaps panel tabs, so every child keeps its
 * own place in the strip instead of sharing one pane.
 *
 * [controller] is the owning session's controller, kept only for turn-footer
 * copy and the model catalog; subagent list/detail state derives from the
 * owner's [ConversationThread] and [SubagentStore]'s child threads.
 */
@Composable
internal fun SubagentPane(
    controller: SessionController,
    store: SubagentStore,
    childSessionId: String?,
    onOpenFile: (ToolFileLocation) -> Unit,
    // Markdown links inside the transcript (linkified file references, grep
    // header/Line rows) route through the session link handler so they open
    // the panel's per-file tabs; the renderers' default would swallow them.
    onOpenUrl: (String) -> Unit = {},
    onNavigate: (String?) -> Unit,
    onBack: () -> Unit = {},
    onTitle: (String) -> Unit = {},
) {
    val owner = controller.conversationThread
    val editorBackground = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance()
        .globalScheme.defaultBackground.toComposeColor()
    LaunchedEffect(childSessionId) {
        if (childSessionId == null) return@LaunchedEffect
        val title = owner.subagentTitle(childSessionId)
        onTitle(title)
        store.openTranscript(childSessionId, owner)
    }
    // Visibility-scoped refresh: poll the mounted child while it runs, then
    // read the settle tail once so the final rows land before polling stops.
    LaunchedEffect(childSessionId) {
        if (childSessionId == null) return@LaunchedEffect
        var polled = false
        while (owner.isSubagentRunning(childSessionId)) {
            delay(SUBAGENT_TRANSCRIPT_POLL_MS)
            store.loadTranscript(childSessionId, owner)
            polled = true
        }
        if (polled) store.loadTranscript(childSessionId, owner)
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(editorBackground),
    ) {
        if (childSessionId == null) {
            SubagentListHeader(owner)
            Box(Modifier.fillMaxWidth().height(1.dp).background(panelSeparator))
            SubagentListSections(owner, controller, store, onNavigate)
        } else {
            val entry = store.transcript(childSessionId)
            SubagentDetailsToolbar(childSessionId, owner, store, onBack)
            Box(Modifier.fillMaxWidth().height(1.dp).background(panelSeparator))
            SubagentDetailsTranscript(childSessionId, entry, owner, controller, onOpenFile, onOpenUrl)
        }
    }
}

//  List state --------------------------------------------------------------

@Composable
private fun SubagentListHeader(owner: ConversationThread) {
    Row(
        Modifier.fillMaxWidth().height(PANE_HEADER_HEIGHT).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = MyMessageBundle.message("subagents.title"),
            color = DevEcoTheme.foreground,
            fontSize = 16.sp,
            lineHeight = 20.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = if (owner.subagentListItems().size == 1) {
                MyMessageBundle.message("subagents.header.tasks.one")
            } else {
                MyMessageBundle.message("subagents.header.tasks", owner.subagentListItems().size)
            },
            color = DevEcoTheme.muted,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SubagentListSections(
    owner: ConversationThread,
    controller: SessionController,
    store: SubagentStore,
    onNavigate: (String?) -> Unit,
) {
    val items = owner.subagentListItems()
    // Creating cards sit with the running section: both are still in flight.
    val running = items.filter {
        owner.subagentDisplayState(it).let { state ->
            state == SubagentState.RUNNING || state == SubagentState.CREATING
        }
    }
    val failed = items.filter { isSubagentFailure(owner.subagentDisplayState(it)) }
    val completed = items.filter { owner.subagentDisplayState(it) == SubagentState.COMPLETED }
    // Stop all only aborts RUNNING children; with creating cards alone the
    // button would be a no-op, so hide it instead of offering dead chrome.
    val anyRunning = running.any { owner.subagentDisplayState(it) == SubagentState.RUNNING }
    val now = rememberSecondTicker(anyRunning)
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 16.dp),
    ) {
        if (running.isNotEmpty()) {
            sectionItems(
                header = MyMessageBundle.message("subagents.scope") + " · " +
                    MyMessageBundle.message("subagents.stat.running", running.size),
                trailing = if (anyRunning) ({ StopAllAction(store, owner) }) else null,
                cards = running,
                owner = owner,
                controller = controller,
                store = store,
                now = now,
                onNavigate = onNavigate,
            )
        }
        if (completed.isNotEmpty()) {
            sectionItems(
                header = MyMessageBundle.message("subagents.scope") + " · " +
                    MyMessageBundle.message("subagents.stat.completed", completed.size),
                trailing = null,
                cards = completed,
                owner = owner,
                controller = controller,
                store = store,
                now = now,
                onNavigate = onNavigate,
            )
        }
        if (failed.isNotEmpty()) {
            sectionItems(
                header = MyMessageBundle.message("subagents.scope") + " · " +
                    MyMessageBundle.message("subagents.stat.failed", failed.size),
                trailing = null,
                cards = failed,
                owner = owner,
                controller = controller,
                store = store,
                now = now,
                onNavigate = onNavigate,
            )
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.sectionItems(
    header: String,
    trailing: (@Composable () -> Unit)?,
    cards: List<ConversationItem>,
    owner: ConversationThread,
    controller: SessionController,
    store: SubagentStore,
    now: Long,
    onNavigate: (String?) -> Unit,
) {
    item(key = "section-$header") {
        Row(
            Modifier.fillMaxWidth().height(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                header,
                color = DevEcoTheme.muted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.weight(1f),
            )
            trailing?.invoke()
        }
        Spacer(Modifier.height(GAP_SECTION_HEADER_CARDS))
    }
    items(cards, key = { it.id }) { item ->
        SubagentCard(item, owner, controller, store, now, onNavigate)
        Spacer(Modifier.height(GAP_BETWEEN_CARDS))
    }
    item(key = "section-gap-$header") { Spacer(Modifier.height(GAP_BETWEEN_SECTIONS - GAP_BETWEEN_CARDS)) }
}

@Composable
private fun StopAllAction(store: SubagentStore, owner: ConversationThread) {
    Row(
        Modifier.clickable { store.stopAll(owner) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(key = DevEcoIcons.iconKey("subagent-stop"), contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            MyMessageBundle.message("subagents.stop.all"),
            color = DevEcoTheme.subagentFail,
            fontSize = 13.sp,
            lineHeight = 16.sp,
        )
    }
}

/**
 * One subagent card: avatar+title, muted status row, then the model name with
 * the running-only stop action (failed cards intentionally carry no action).
 */
@Composable
private fun SubagentCard(
    item: ConversationItem,
    owner: ConversationThread,
    controller: SessionController,
    store: SubagentStore,
    now: Long,
    onNavigate: (String?) -> Unit,
) {
    val state = owner.subagentDisplayState(item)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CARD_RADIUS))
            // Same fill as the chat's user bubble so the card reads against the
            // pane background in every theme.
            .background(DevEcoTheme.userBubbleBg)
            // A creating card has no child session yet: nothing to navigate to.
            .clickable { owner.subagentChildId(item)?.let(onNavigate) }
            .padding(horizontal = CARD_PADDING_H, vertical = CARD_PADDING_V),
    ) {
        Row(
            Modifier.fillMaxWidth().height(ROW_TITLE_HEIGHT),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SubagentAvatar(owner.subagentOrdinal(item))
            Spacer(Modifier.width(8.dp))
            Text(
                subagentCardTitle(item),
                color = DevEcoTheme.foreground,
                fontSize = 14.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(GAP_TITLE_STATUS))
        Row(Modifier.fillMaxWidth().padding(start = TEXT_INDENT)) {
            SubagentStateTexts(
                state,
                elapsed = if (state == SubagentState.RUNNING) {
                    formatSubagentElapsed(now - owner.subagentStartedAt(item))
                } else {
                    null
                },
            )
        }
        val model = controller.subagentModelDisplay(item)
        LaunchedEffect(item.id, model) {
            if (model == null) controller.noteMissingSubagentModel(item.id)
        }
        // The action row only renders when it has something to show: the stop
        // button on running cards, or a known model on any card.
        if (model != null || state == SubagentState.RUNNING) {
            Spacer(Modifier.height(GAP_STATUS_ACTION))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    model.orEmpty(),
                    color = DevEcoTheme.muted,
                    fontSize = 12.sp,
                    lineHeight = ROW_MODEL_HEIGHT.value.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = TEXT_INDENT),
                )
                when (state) {
                    SubagentState.RUNNING -> CardActionButton(
                        label = MyMessageBundle.message("subagents.stop"),
                        onClick = { owner.subagentChildId(item)?.let(store::stop) },
                    )

                    SubagentState.CREATING -> {}
                    SubagentState.FAILED -> {}
                    SubagentState.CREATE_FAILED -> {}
                    SubagentState.COMPLETED -> {}
                }
            }
        }
    }
}

@Composable
private fun CardActionButton(label: String, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    Box(
        Modifier
            .height(ACTION_BUTTON_HEIGHT)
            .widthIn(min = 64.dp)
            .clip(RoundedCornerShape(4.dp))
            .border(1.dp, actionButtonBorder, RoundedCornerShape(4.dp))
            .background(if (hovered) DevEcoTheme.muted.copy(alpha = 0.12f) else Color.Transparent)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = DevEcoTheme.foreground,
            fontSize = 13.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

// kotlinx JsonObject implements Map, so both branches only fetch; the
// primitive unwrap afterwards handles either value type.
internal fun subagentModelMetaOf(rawOutput: Any?): Pair<String, String>? {
    val metadata = when (rawOutput) {
        is JsonObject -> rawOutput["metadata"]
        is Map<*, *> -> rawOutput["metadata"]
        else -> null
    }
    val model = when (metadata) {
        is JsonObject -> metadata["model"]
        is Map<*, *> -> metadata["model"]
        else -> null
    }
    fun field(key: String): String? = when (model) {
        is JsonObject -> (model[key] as? JsonPrimitive)?.contentOrNull
        is Map<*, *> -> when (val value = model[key]) {
            is String -> value
            is JsonPrimitive -> value.contentOrNull
            else -> null
        }
        else -> null
    }
    val provider = field("providerID")
    val id = field("modelID") ?: field("modelId")
    return if (provider.isNullOrBlank() || id.isNullOrBlank()) null else provider to id
}

//  Detail state ------------------------------------------------------------

@Composable
private fun SubagentDetailsToolbar(
    childSessionId: String,
    owner: ConversationThread,
    store: SubagentStore,
    onBack: () -> Unit,
) {
    val running = owner.isSubagentRunning(childSessionId)
    val child = owner.subagentListItems().firstOrNull { owner.subagentChildId(it) == childSessionId }
    Row(
        Modifier.fillMaxWidth().height(PANE_HEADER_HEIGHT).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.clickable(onClick = onBack).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                key = AllIconsKeys.General.ChevronRight,
                contentDescription = MyMessageBundle.message("session.subagent.details.back"),
                modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = 180f },
                tint = DevEcoTheme.muted,
            )
        }
        Spacer(Modifier.width(12.dp))
        Box(Modifier.width(1.dp).height(16.dp).background(panelSeparator))
        Spacer(Modifier.width(12.dp))
        if (child != null) {
            SubagentAvatar(owner.subagentOrdinal(child))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = owner.subagentTitle(childSessionId),
            color = DevEcoTheme.foreground,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (running) {
            ToolbarButton(
                icon = {
                    Icon(
                        key = DevEcoIcons.iconKey("subagent-stop"),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                description = MyMessageBundle.message("session.subagent.details.stop"),
                onClick = { store.stop(childSessionId) },
            )
        }
    }
}

@Composable
private fun ToolbarButton(
    icon: @Composable () -> Unit,
    description: String,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    Box(
        Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(if (hovered) DevEcoTheme.muted.copy(alpha = 0.12f) else Color.Transparent)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        icon()
    }
}

@Composable
private fun SubagentDetailsTranscript(
    childSessionId: String,
    entry: ChildTranscript?,
    owner: ConversationThread,
    controller: SessionController,
    onOpenFile: (ToolFileLocation) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val card = DevEcoTheme.userBubbleBg
    val muted = DevEcoTheme.muted
    val items = entry?.thread?.items().orEmpty()
    val loading = entry?.loading ?: true
    when {
        entry?.error != null && items.isEmpty() -> CenteredNotice(
            MyMessageBundle.message("session.subagent.details.error"),
            DevEcoTheme.danger,
        )

        items.isEmpty() && !loading -> CenteredNotice(
            MyMessageBundle.message("session.subagent.details.empty"),
            muted,
        )

        else -> {
            val groups = groupMessages(items)
            val anchors = remember(groups, entry?.startedAt) {
                turnFooterAnchors(
                    groups = groups,
                    initialTurnStartedAt = entry?.startedAt ?: 0,
                )
            }
            val running = owner.isSubagentRunning(childSessionId)
            val rows = remember(groups, running) {
                conversationRows(
                    groups,
                    expandedTurnStartIndex = if (running) 0 else null,
                )
            }
            val truncatedCount = entry?.takeIf { it.truncated }?.messageCount
            val expandedTools = remember(childSessionId) { mutableStateMapOf<String, Boolean>() }
            val expandedThoughts = remember(childSessionId) { mutableStateMapOf<String, Boolean>() }
            val listState = rememberLazyListState()
            // Follow the tail while the child streams, unless the user scrolled up.
            var followTail by remember(childSessionId) { mutableStateOf(true) }
            LaunchedEffect(listState) {
                snapshotFlow { listState.canScrollForward }.collectLatest { followTail = !it }
            }
            LaunchedEffect(items.size, running) {
                if (followTail && rows.isNotEmpty()) {
                    // The truncated/loading notices sit before the groups in the
                    // LazyColumn, so the last group's item index is shifted by
                    // one per notice; scrolling to the list index would stop one
                    // item short.
                    val prefix = (if (truncatedCount != null) 1 else 0) +
                        (if (items.isEmpty() && loading) 1 else 0)
                    listState.scrollToItem(prefix + rows.lastIndex)
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                if (truncatedCount != null) {
                    item(key = "truncated-notice") {
                        Text(
                            MyMessageBundle.message("session.subagent.details.truncated", truncatedCount),
                            color = muted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                }
                if (items.isEmpty() && loading) {
                    item(key = "loading-notice") {
                        CenteredNotice(MyMessageBundle.message("session.subagent.details.loading"), muted)
                    }
                }
                items(rows, key = { it.id }) { row ->
                    if (row is ConversationRow.Activity) {
                        val expanded = expandedTools[row.id] ?: false
                        ActivityBatchItem(
                            groups = row.groups,
                            expanded = expanded,
                            muted = muted,
                            onToggle = { expandedTools[row.id] = !expanded },
                            debugItemCount = row.groups.sumOf { it.group.children.size + 1 },
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                row.groups.forEach { indexed ->
                                    TranscriptGroup(
                                        group = indexed.group,
                                        card = card,
                                        muted = muted,
                                        expandedTools = expandedTools,
                                        expandedThoughts = expandedThoughts,
                                        onOpenFile = onOpenFile,
                                        onOpenUrl = onOpenUrl,
                                    )
                                }
                            }
                        }
                        return@items
                    }
                    if (row is ConversationRow.Process) {
                        val activityGroups = row.activityGroups
                        if (processHasVisibleActivity(activityGroups)) {
                            val rowKey = row.activityRowId ?: row.id
                            val expanded = expandedTools[rowKey] ?: false
                            val durationText = row.groups.firstNotNullOfOrNull {
                                anchors.turnDurationByAnchorId[it.group.parent.id]
                            }?.takeIf { it > 0 }?.let {
                                MyMessageBundle.message(
                                    "session.turn.duration.label",
                                    MessageTimeFormatter.formatDuration(it),
                                )
                            }
                            AgentProcessItem(
                                header = {
                                    AgentProcessTextHeader(
                                        durationText ?: processHeaderText(
                                            row.groups.flatMap {
                                                listOf(it.group.parent) + it.group.children
                                            },
                                        ),
                                        muted,
                                    )
                                },
                                expanded = expanded,
                                muted = muted,
                                onToggle = { expandedTools[rowKey] = !expanded },
                                debugItemCount = activityGroups.sumOf { it.group.children.size + 1 },
                            ) {
                                Column(Modifier.fillMaxWidth()) {
                                    agentProcessSections(activityGroups).forEach { section ->
                                        when (section) {
                                            is AgentProcessSection.Group -> TranscriptGroup(
                                                group = section.group.group,
                                                card = card,
                                                muted = muted,
                                                expandedTools = expandedTools,
                                                expandedThoughts = expandedThoughts,
                                                onOpenFile = onOpenFile,
                                                onOpenUrl = onOpenUrl,
                                            )

                                            is AgentProcessSection.Batch -> {
                                                val batchKey = activityBatchKey(section.groups)
                                                val batchExpanded = expandedTools[batchKey] ?: false
                                                ActivityBatchItem(
                                                    groups = section.groups,
                                                    expanded = batchExpanded,
                                                    muted = muted,
                                                    onToggle = {
                                                        expandedTools[batchKey] = !batchExpanded
                                                    },
                                                    debugItemCount = section.groups.sumOf {
                                                        it.group.children.size + 1
                                                    },
                                                ) {
                                                    Column(Modifier.fillMaxWidth()) {
                                                        section.groups.forEach { indexed ->
                                                            TranscriptGroup(
                                                                group = indexed.group,
                                                                card = card,
                                                                muted = muted,
                                                                expandedTools = expandedTools,
                                                                expandedThoughts = expandedThoughts,
                                                                onOpenFile = onOpenFile,
                                                                onOpenUrl = onOpenUrl,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        row.finalBodies.forEachIndexed { bodyIndex, indexed ->
                            Spacer(
                                Modifier.height(
                                    if (bodyIndex == 0) {
                                        DevEcoTheme.turnNodeTop.dp
                                    } else {
                                        (DevEcoTheme.nodeGap + 2 * DevEcoTheme.nodePadding).dp
                                    },
                                ),
                            )
                            TranscriptGroup(
                                group = indexed.group,
                                card = card,
                                muted = muted,
                                expandedTools = expandedTools,
                                expandedThoughts = expandedThoughts,
                                onOpenFile = onOpenFile,
                                onOpenUrl = onOpenUrl,
                            )
                        }
                        return@items
                    }
                    TranscriptGroup(
                        group = row.groups.single().group,
                        card = card,
                        muted = muted,
                        expandedTools = expandedTools,
                        expandedThoughts = expandedThoughts,
                        onOpenFile = onOpenFile,
                        onOpenUrl = onOpenUrl,
                    )
                }
                if (!running && items.isNotEmpty()) {
                    item(key = "panel-turn-footer") {
                        SubagentDetailsFooter(childSessionId, entry, items, owner, controller, muted)
                    }
                }
                if (running) {
                    item(key = "panel-generating") {
                        Row(
                            Modifier.fillMaxWidth().padding(top = DevEcoTheme.messageSpacingTop.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OrbitingLoadingIndicator(
                                modifier = Modifier.size(DevEcoTheme.loadingIndicatorSize.dp),
                                ringColor = DevEcoTheme.loadingIndicatorColor,
                                ballColor = DevEcoTheme.loadingIndicatorColor,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                MyMessageBundle.message("session.status.responding"),
                                color = DevEcoTheme.loadingIndicatorColor,
                                fontSize = DevEcoTheme.loadingTextSize.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** One transcript group rendered with the same item renderer as the main list. */
@Composable
private fun TranscriptGroup(
    group: MessageGroup,
    card: Color,
    muted: Color,
    expandedTools: MutableMap<String, Boolean>,
    expandedThoughts: MutableMap<String, Boolean>,
    onOpenFile: (ToolFileLocation) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val editorBackground = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance()
        .globalScheme.defaultBackground.toComposeColor()
    val mergedChildren = emptyList<ConversationItem>()
    // Reasoning children never render as separate rows: the parent row already
    // carries the merged text via textOverride, so listing them again would
    // duplicate every line when the group is expanded (same rule as the main list).
    val separateChildren = if (group.parent is ConversationItem.Assistant.Thought) {
        emptyList()
    } else {
        group.children.filter { it !in mergedChildren }
    }
    // Same expansion routing as the main list: reasoning groups expand via
    // expandedThoughts, tool groups via expandedTools.
    val isParentExpanded = when (group.parent) {
        is ConversationItem.Assistant.Thought -> expandedThoughts[group.parent.id] ?: false
        is ConversationToolItem -> expandedTools[group.parent.id] ?: false
        else -> true
    }
    val showsChildren = isParentExpanded && separateChildren.isNotEmpty()
    Column(Modifier.fillMaxWidth().padding(bottom = DevEcoTheme.nodeGap.dp)) {
        SessionMessageItem(
            group.parent,
            card,
            muted,
            DevEcoTheme.accent,
            editorBackground,
            expandedThoughts,
            expandedTools,
            onOpenFile = onOpenFile,
            preserveScroll = { it() },
            onOpenUrl = onOpenUrl,
            children = mergedChildren,
            textOverride = group.displayText,
        )
        if (showsChildren) {
            Spacer(Modifier.height((DevEcoTheme.nodeGap + DevEcoTheme.nodePadding).dp))
            Column(Modifier.fillMaxWidth()) {
                separateChildren.forEachIndexed { index, child ->
                    if (index > 0) Spacer(Modifier.height(DevEcoTheme.nodeGap.dp))
                    SessionMessageItem(
                        child,
                        card,
                        muted,
                        DevEcoTheme.accent,
                        editorBackground,
                        expandedThoughts,
                        expandedTools,
                        onOpenFile = onOpenFile,
                        preserveScroll = { it() },
                        onOpenUrl = onOpenUrl,
                        isChild = true,
                    )
                }
            }
        }
    }
}

/**
 * Terminal marker of the child turn, same footer the main chat draws: copy
 * action plus relative time, or the failed-status line. The synthetic final
 * assistant item carries the child's end time so the timestamp is the real
 * one, not the synthesis moment.
 */
@Composable
private fun SubagentDetailsFooter(
    childSessionId: String,
    entry: ChildTranscript?,
    items: List<ConversationItem>,
    owner: ConversationThread,
    controller: SessionController,
    muted: Color,
) {
    val child = owner.subagentListItems()
        .firstOrNull { owner.subagentChildId(it) == childSessionId }
    // End time: the transcript's own stamp is authoritative (survives replayed
    // cancelled cards whose tool part lost metadata); the parent card only fills
    // the gap when the page cap dropped the final message.
    val endedAt = entry?.thread?.transcriptEndedAt()?.takeIf { it > 0 }
        ?: child?.completedAt?.takeIf { it > 0 }
        ?: child?.createdAt
        ?: 0L
    // Failed when the card says so, or when the transcript's last message ended
    // on a durable error even though the task tool reported completed (the child
    // errored on its own turn, e.g. provider rate limit).
    val transcriptError = entry?.thread?.terminalTranscriptError()
    val failedLine = transcriptError
        ?: child?.let { owner.subagentDisplayState(it) }
            ?.takeIf(::isSubagentFailure)
            ?.let { MyMessageBundle.message(stateMessageKey(it)) }
    val footerSource = items.lastOrNull {
        it is ConversationItem.Assistant.Text && it.text.isNotBlank()
    } as? ConversationItem.Assistant.Text
    val footerItem = footerSource?.let {
        ConversationItem.agent(
            id = it.id,
            text = it.text,
            state = it.state,
            creditExhausted = it.creditExhausted,
            createdAt = endedAt,
            completedAt = endedAt,
            sourceMessageId = it.sourceMessageId,
        )
    }
    TurnFooter(
        item = footerItem,
        controller = controller,
        status = if (failedLine != null) TurnTerminalStatus("failed", endedAt, failedLine) else null,
        muted = muted,
        modifier = Modifier.padding(top = DevEcoTheme.actionRowGap.dp),
    )
}

@Composable
private fun CenteredNotice(text: String, accent: Color) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = accent, fontSize = 13.sp)
    }
}
