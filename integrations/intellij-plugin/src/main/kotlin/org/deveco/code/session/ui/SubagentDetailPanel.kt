package org.deveco.code.session.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentclientprotocol.model.ToolCallStatus
import com.intellij.ui.JBColor
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.SubagentDetailsState
import org.deveco.code.session.model.SubagentDetailsView
import org.deveco.code.session.model.SubagentTab
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.toolKind
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.ToolItem as ConversationToolItem
import org.deveco.code.session.model.conversation.TurnTerminalStatus
import org.deveco.code.session.model.conversation.kind
import org.deveco.code.session.model.conversation.groupMessages
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.model.conversation.toolItemFrom
import org.deveco.code.session.ui.messages.SubagentIcon
import org.deveco.code.session.ui.messages.SubagentState
import org.deveco.code.session.ui.messages.TurnFooter
import org.deveco.code.session.ui.messages.subagentCardTitle
import org.deveco.code.session.ui.messages.subagentStateOf
import org.deveco.code.session.ui.messages.subagentStatusLine
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val PANE_HEADER_HEIGHT = 40.dp
private val TAB_STRIP_HEIGHT = 32.dp
private val TAB_CHIP_HEIGHT = 24.dp
private val TAB_CHIP_RADIUS = 6.dp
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
private val GAP_BETWEEN_SECTIONS = 16.dp
private val TEXT_INDENT = 24.dp

private val panelSeparator: Color
    get() = JBColor.namedColor("Group.separatorColor", 0xD0D7DE).toComposeColor()
private val tabChipBorder: Color
    get() = JBColor(0xC9CCD3, 0x46484E).toComposeColor()
private val actionButtonBorder: Color
    get() = JBColor(0xC9CCD3, 0x46484E).toComposeColor()

/** Persisted pane width (dp, int) in the IDE's application-level properties. */
internal const val SUBAGENT_PANEL_WIDTH_KEY = "deveco.subagent.details.panel.width"

internal val PANEL_MIN_WIDTH = 240.dp

/**
 * Thin vertical drag handle between the chat column and the pane: horizontal
 * drags resize the pane, the caller clamps and persists.
 */
@Composable
internal fun SubagentPanelResizeHandle(
    onDrag: (Dp) -> Unit,
    onDragEnd: () -> Unit,
) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    Box(
        Modifier
            .width(4.dp)
            .fillMaxHeight()
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragEnd = { onDragEnd() },
                    onDragCancel = { onDragEnd() },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        onDrag(with(density) { dragAmount.x.toDp() })
                    },
                )
            },
    )
}

/**
 * Right-hand pane inside the DevEco Code panel: an in-panel tab strip over the
 * subagent views. Each tab is either the session's subagent list or one
 * child's transcript; Back flips the active tab between the two in place.
 */
@Composable
internal fun SubagentPane(
    controller: SessionController,
    width: Dp,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    val editorBackground = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance()
        .globalScheme.defaultBackground.toComposeColor()
    Column(
        Modifier
            .fillMaxHeight()
            .width(width)
            .background(editorBackground)
            .drawBehind {
                drawLine(
                    color = panelSeparator,
                    start = Offset(0f, 0f),
                    end = Offset(0f, size.height),
                    strokeWidth = 1f,
                )
            },
    ) {
        SubagentTabStrip(controller)
        val tab = controller.activeSubagentTab
        if (tab != null) {
            if (tab.view == SubagentDetailsView.LIST) {
                SubagentListHeader(controller)
                Box(Modifier.fillMaxWidth().height(1.dp).background(panelSeparator))
                SubagentListSections(controller)
            } else {
                val state = controller.subagentDetailStates[tab.childSessionId]
                    ?: SubagentDetailsState(tab.childSessionId, tab.title, loading = true)
                SubagentDetailsToolbar(state, controller)
                Box(Modifier.fillMaxWidth().height(1.dp).background(panelSeparator))
                SubagentDetailsTranscript(state, controller, onOpenFile)
            }
        }
    }
}

//  Tab strip ---------------------------------------------------------------

@Composable
private fun SubagentTabStrip(controller: SessionController) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(TAB_STRIP_HEIGHT)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        controller.subagentTabs.forEach { tab ->
            SubagentTabChip(tab, tab.id == controller.activeSubagentTabId, controller)
        }
    }
}

/** Active tab is a bordered chip; inactive tabs are plain text with a close x. */
@Composable
private fun SubagentTabChip(
    tab: SubagentTab,
    active: Boolean,
    controller: SessionController,
) {
    Row(
        Modifier
            .height(TAB_CHIP_HEIGHT)
            .clip(RoundedCornerShape(TAB_CHIP_RADIUS))
            .then(
                if (active) {
                    Modifier
                        .border(1.dp, tabChipBorder, RoundedCornerShape(TAB_CHIP_RADIUS))
                        .background(DevEcoTheme.userBubbleBg)
                } else {
                    Modifier
                },
            )
            .clickable { controller.selectSubagentTab(tab.id) }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            tab.title.ifBlank { MyMessageBundle.message("subagents.title") },
            color = if (active) DevEcoTheme.foreground else DevEcoTheme.muted,
            fontSize = 13.sp,
            lineHeight = 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 160.dp),
        )
        Spacer(Modifier.width(4.dp))
        Box(
            Modifier.size(16.dp).clickable { controller.closeSubagentTab(tab.id) },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = AllIconsKeys.Actions.Close,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = DevEcoTheme.muted,
            )
        }
    }
}

//  List state --------------------------------------------------------------

@Composable
private fun SubagentListHeader(controller: SessionController) {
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
            text = if (controller.subagentListItems().size == 1) {
                MyMessageBundle.message("subagents.header.tasks.one")
            } else {
                MyMessageBundle.message("subagents.header.tasks", controller.subagentListItems().size)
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
private fun SubagentListSections(controller: SessionController) {
    val items = controller.subagentListItems()
    val running = items.filter { controller.subagentDisplayState(it) == SubagentState.RUNNING }
    val failed = items.filter { controller.subagentDisplayState(it) == SubagentState.FAILED }
    val completed = items.filter { controller.subagentDisplayState(it) == SubagentState.COMPLETED }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 16.dp),
    ) {
        if (running.isNotEmpty()) {
            sectionItems(
                header = MyMessageBundle.message("subagents.scope") + " · " +
                    MyMessageBundle.message("subagents.stat.running", running.size),
                trailing = { StopAllAction(controller) },
                cards = running,
                controller = controller,
            )
        }
        if (completed.isNotEmpty()) {
            sectionItems(
                header = MyMessageBundle.message("subagents.scope") + " · " +
                    MyMessageBundle.message("subagents.stat.completed", completed.size),
                trailing = null,
                cards = completed,
                controller = controller,
            )
        }
        if (failed.isNotEmpty()) {
            sectionItems(
                header = MyMessageBundle.message("subagents.scope") + " · " +
                    MyMessageBundle.message("subagents.stat.failed", failed.size),
                trailing = null,
                cards = failed,
                controller = controller,
            )
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.sectionItems(
    header: String,
    trailing: (@Composable () -> Unit)?,
    cards: List<ConversationItem>,
    controller: SessionController,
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
        SubagentCard(item, controller)
        Spacer(Modifier.height(GAP_BETWEEN_CARDS))
    }
    item(key = "section-gap-$header") { Spacer(Modifier.height(GAP_BETWEEN_SECTIONS - GAP_BETWEEN_CARDS)) }
}

@Composable
private fun StopAllAction(controller: SessionController) {
    Row(
        Modifier.clickable { controller.stopAllSubagents() },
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
 * One subagent card: icon+title, status line, then the model name with the
 * running-only stop action (failed cards intentionally carry no action).
 */
@Composable
private fun SubagentCard(item: ConversationItem, controller: SessionController) {
    val state = controller.subagentDisplayState(item)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CARD_RADIUS))
            // Same fill as the chat's user bubble so the card reads against the
            // pane background in every theme.
            .background(DevEcoTheme.userBubbleBg)
            .clickable { controller.openSubagentDetailsFromList(item) }
            .padding(horizontal = CARD_PADDING_H, vertical = CARD_PADDING_V),
    ) {
        Row(
            Modifier.fillMaxWidth().height(ROW_TITLE_HEIGHT),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SubagentIcon(state)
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
        Text(
            controller.subagentDisplayStatusLine(item),
            color = if (state == SubagentState.FAILED) DevEcoTheme.subagentFail else DevEcoTheme.muted,
            fontSize = 12.sp,
            lineHeight = ROW_STATUS_HEIGHT.value.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(start = TEXT_INDENT),
        )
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
                        onClick = { controller.subagentChildId(item)?.let(controller::stopSubagent) },
                    )

                    SubagentState.FAILED -> {}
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
private fun SubagentDetailsToolbar(state: SubagentDetailsState, controller: SessionController) {
    val running = controller.isSubagentRunning(state.childSessionId)
    val child = controller.subagentListItems().firstOrNull { controller.subagentChildId(it) == state.childSessionId }
    val failed = !running && controller.subagentTranscriptError(state) != null
    Row(
        Modifier.fillMaxWidth().height(PANE_HEADER_HEIGHT).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.clickable { controller.showSubagentDetailsList() }.padding(horizontal = 4.dp),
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
        if (failed) {
            SubagentIcon(SubagentState.FAILED)
            Spacer(Modifier.width(8.dp))
        } else if (child != null) {
            SubagentIcon(subagentStateOf(child))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = state.title,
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
                onClick = { controller.stopSubagent(state.childSessionId) },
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
    state: SubagentDetailsState,
    controller: SessionController,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    val card = DevEcoTheme.userBubbleBg
    val muted = DevEcoTheme.muted
    when {
        state.error != null && state.entries.isEmpty() -> CenteredNotice(
            MyMessageBundle.message("session.subagent.details.error"),
            DevEcoTheme.danger,
        )

        state.entries.isEmpty() && !state.loading -> CenteredNotice(
            MyMessageBundle.message("session.subagent.details.empty"),
            muted,
        )

        else -> {
            val synthetic = remember(state.entries) { transcriptToChatItems(state.entries) }
            val groups = remember(synthetic) { groupMessages(synthetic) }
            val expandedTools = remember(state.childSessionId) { mutableStateMapOf<String, Boolean>() }
            val expandedThoughts = remember(state.childSessionId) { mutableStateMapOf<String, Boolean>() }
            val running = controller.isSubagentRunning(state.childSessionId)
            val listState = rememberLazyListState()
            // Follow the tail while the child streams, unless the user scrolled up.
            var followTail by remember(state.childSessionId) { mutableStateOf(true) }
            LaunchedEffect(listState) {
                snapshotFlow { listState.canScrollForward }.collectLatest { followTail = !it }
            }
            LaunchedEffect(state.entries.size, running) {
                if (followTail && groups.isNotEmpty()) {
                    // The truncated/loading notices sit before the groups in the
                    // LazyColumn, so the last group's item index is shifted by
                    // one per notice; scrolling to the list index would stop one
                    // item short.
                    val prefix = (if (state.truncated) 1 else 0) +
                        (if (state.entries.isEmpty() && state.loading) 1 else 0)
                    listState.scrollToItem(prefix + groups.lastIndex)
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                if (state.truncated) {
                    item(key = "truncated-notice") {
                        Text(
                            MyMessageBundle.message("session.subagent.details.truncated", state.messageCount),
                            color = muted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                }
                if (state.entries.isEmpty() && state.loading) {
                    item(key = "loading-notice") {
                        CenteredNotice(MyMessageBundle.message("session.subagent.details.loading"), muted)
                    }
                }
                items(groups, key = { it.parent.id }) { group ->
                    TranscriptGroup(
                        group = group,
                        card = card,
                        muted = muted,
                        expandedTools = expandedTools,
                        expandedThoughts = expandedThoughts,
                        onOpenFile = onOpenFile,
                    )
                }
                if (!running && synthetic.isNotEmpty()) {
                    item(key = "panel-turn-footer") {
                        SubagentDetailsFooter(state, controller, synthetic, muted)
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
) {
    val editorBackground = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance()
        .globalScheme.defaultBackground.toComposeColor()
    val parentTool = group.parent as? ConversationToolItem
    val mergedChildren = if (parentTool != null) {
        group.children.filter { child ->
            val childTool = child as? ConversationToolItem
            childTool?.kind() != null &&
                (parentTool.kind() == null || childTool.kind() == parentTool.kind())
        }
    } else {
        emptyList()
    }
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
            emptyMap(),
            onOpenFile = onOpenFile,
            preserveScroll = { it() },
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
                        emptyMap(),
                        onOpenFile = onOpenFile,
                        preserveScroll = { it() },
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
    state: SubagentDetailsState,
    controller: SessionController,
    synthetic: List<ConversationItem>,
    muted: Color,
) {
    val child = controller.subagentListItems()
        .firstOrNull { controller.subagentChildId(it) == state.childSessionId }
    // End time: the transcript's own stamp is authoritative (survives replayed
    // cancelled cards whose tool part lost metadata); the parent card only fills
    // the gap when the page cap dropped the final message.
    val endedAt = controller.subagentTranscriptEndedAt(state)
        .takeIf { it > 0 }
        ?: child?.completedAt?.takeIf { it > 0 }
        ?: child?.createdAt
        ?: 0L
    // Failed when the card says so, or when the transcript's last message ended
    // on a durable error even though the task tool reported completed (the child
    // errored on its own turn, e.g. provider rate limit).
    val transcriptError = controller.subagentTranscriptError(state)
    val failedLine = when {
        child != null && subagentStateOf(child) == SubagentState.FAILED ->
            subagentStatusLine(child).takeIf { it.isNotBlank() } ?: transcriptError
        transcriptError != null -> transcriptError
        else -> null
    }
    val footerSource = synthetic.lastOrNull {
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

/**
 * Maps transcript entries onto synthetic [ConversationItem]s so the pane can
 * reuse the main list's renderers (markdown, tool rows, merged tool groups,
 * thoughts).
 */
internal fun transcriptToChatItems(entries: List<DevEcoHttpApi.TranscriptEntry>): List<ConversationItem> =
    entries.mapNotNull { entry ->
        // The dispatch prompt is model-facing instruction text, not subagent
        // activity; the pane shows what the subagent did, not what it was told.
        if (entry.kind == DevEcoHttpApi.TranscriptKind.TEXT && entry.role == "user") return@mapNotNull null
        when (entry.kind) {
            DevEcoHttpApi.TranscriptKind.TEXT -> ConversationItem.agent(
                id = entry.id,
                text = entry.text,
                createdAt = entry.createdAt,
                completedAt = entry.completedAt,
            )

            DevEcoHttpApi.TranscriptKind.REASONING ->
                ConversationItem.thought(
                    id = entry.id,
                    text = entry.text,
                    createdAt = entry.createdAt,
                    completedAt = entry.completedAt,
                )

            DevEcoHttpApi.TranscriptKind.TOOL -> {
                val tool = entry.tool ?: return@mapNotNull null
                val kind = toolKind(tool.name)
                val status = when (tool.status) {
                    "completed" -> ToolCallStatus.COMPLETED
                    "error" -> ToolCallStatus.FAILED
                    else -> ToolCallStatus.IN_PROGRESS
                }
                toolItemFrom(
                    com.agentclientprotocol.model.SessionUpdate.ToolCall(
                        toolCallId = com.agentclientprotocol.model.ToolCallId(entry.id),
                        title = tool.title?.takeIf { it.isNotBlank() } ?: tool.name,
                        kind = kind,
                        status = status,
                        content = listOf(
                            com.agentclientprotocol.model.ToolCallContent.Content(
                                com.agentclientprotocol.model.ContentBlock.Text(tool.output.orEmpty()),
                            ),
                        ),
                        locations = emptyList(),
                        rawInput = parseJsonMapToJson(tool.input),
                        rawOutput = null,
                        _meta = JsonObject(mapOf("tool_name" to JsonPrimitive(tool.name))),
                    ),
                    createdAt = entry.createdAt,
                    completedAt = entry.completedAt,
                )
            }

            DevEcoHttpApi.TranscriptKind.ERROR -> ConversationItem.system(
                id = entry.id,
                title = MyMessageBundle.message("session.tool.call"),
                text = entry.text,
                createdAt = entry.createdAt,
                completedAt = entry.completedAt,
            )
        }
    }

/** Pretty-printed tool input JSON back into the JsonElement the renderers parse. */
private fun parseJsonMapToJson(json: String?): JsonElement? =
    json?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
