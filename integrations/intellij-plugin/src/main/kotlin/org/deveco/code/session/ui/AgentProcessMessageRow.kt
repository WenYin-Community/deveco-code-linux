package org.deveco.code.session.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.subagentChildId
import org.deveco.code.session.model.subagentOrdinal
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.IndexedMessageGroup
import org.deveco.code.session.model.conversation.TurnFooterAnchors
import org.deveco.code.session.model.conversation.TurnTerminalStatus
import org.deveco.code.session.panel.PanelTabType
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.ui.messages.MessageTimeFormatter
import org.deveco.code.session.ui.messages.SubagentCompletionCard
import org.deveco.code.session.ui.messages.SubagentSummaryRow
import org.deveco.code.session.ui.messages.SubagentCompletionSpacing
import org.deveco.code.session.ui.messages.completionBannerFirstTop
import org.deveco.code.session.ui.messages.completionCardSpacings
import org.deveco.code.session.ui.messages.TurnFooter
import org.deveco.code.session.ui.selection.processFooterAnchor

internal fun processStartsExpanded(status: TurnTerminalStatus?): Boolean = status != null

@Composable
internal fun AgentActivityMessageRow(
    row: ConversationRow.Activity,
    isFirstRow: Boolean,
    followsUser: Boolean,
    ownerThread: ConversationThread,
    card: Color,
    muted: Color,
    accent: Color,
    conversationBackground: Color,
    controller: SessionController,
    onOpenFile: (ToolFileLocation) -> Unit,
    preserveScroll: ((() -> Unit) -> Unit),
    onOpenUrl: (String) -> Unit,
    onOpenPanelView: (PanelTabType, String?) -> Unit,
    completionBanners: Map<Int, List<ConversationItem>>,
    turnSummarySlots: Map<Int, List<ConversationItem>>,
    groupBringIntoViewRequesters: MutableMap<String, BringIntoViewRequester>,
    onContentLayoutChanged: () -> Unit,
    inheritedExpanded: Boolean? = null,
) {
    LaunchedEffect(row.id, inheritedExpanded) {
        if (inheritedExpanded == true && row.id !in controller.expandedTools) {
            controller.expandedTools[row.id] = true
        }
    }
    val expanded = controller.expandedTools[row.id] ?: inheritedExpanded ?: false
    val slotPlacement = activitySlotPlacement(row.groups, expanded)
    Box(
        Modifier
            .fillMaxWidth()
            .onSizeChanged { onContentLayoutChanged() }
            .padding(
                start = DevEcoTheme.messageHorizontalPadding.dp,
                end = DevEcoTheme.messageHorizontalPadding.dp,
                top = when {
                    isFirstRow -> DevEcoTheme.firstMessageTop.dp
                    followsUser -> DevEcoTheme.replyTopSpacing.dp
                    else -> DevEcoTheme.turnNodeTop.dp
                },
                bottom = DevEcoTheme.nodePadding.dp,
            ),
    ) {
        Column(Modifier.fillMaxWidth()) {
            ActivityBatchItem(
                groups = row.groups,
                expanded = expanded,
                muted = muted,
                onToggle = {
                    preserveScroll { controller.expandedTools[row.id] = !expanded }
                },
                debugItemCount = row.groups.sumOf { it.group.children.size + 1 },
                findItemId = row.id,
            ) {
                Column(Modifier.fillMaxWidth()) {
                    slotPlacement.inline.forEachIndexed { index, indexed ->
                        if (index > 0) {
                            Spacer(
                                Modifier.height(
                                    (DevEcoTheme.nodeGap + 2 * DevEcoTheme.nodePadding).dp,
                                ),
                            )
                        }
                        key(indexed.group.parent.id) {
                            GroupBringIntoView(
                                parentId = indexed.group.parent.id,
                                requesters = groupBringIntoViewRequesters,
                            ) {
                                ConversationGroupBody(
                                    group = indexed.group,
                                    ownerThread = ownerThread,
                                    card = card,
                                    muted = muted,
                                    accent = accent,
                                    conversationBackground = conversationBackground,
                                    expandedThoughts = controller.expandedThoughts,
                                    expandedTools = controller.expandedTools,
                                    onOpenFile = onOpenFile,
                                    preserveScroll = preserveScroll,
                                    onOpenUrl = onOpenUrl,
                                    controller = controller,
                                    onOpenSubagentDetails = {
                                        onOpenPanelView(
                                            PanelTabType.SUBAGENTS,
                                            ownerThread.subagentChildId(it),
                                        )
                                    },
                                )
                            }
                            AgentGroupSlots(
                                groups = listOf(indexed),
                                firstTop = completionBannerFirstTop(indexed.group.parent),
                                ownerThread = ownerThread,
                                completionBanners = completionBanners,
                                turnSummarySlots = turnSummarySlots,
                                onOpenPanelView = onOpenPanelView,
                            )
                        }
                    }
                }
            }
            AgentGroupSlots(
                groups = slotPlacement.afterFold,
                ownerThread = ownerThread,
                completionBanners = completionBanners,
                turnSummarySlots = turnSummarySlots,
                onOpenPanelView = onOpenPanelView,
            )
        }
    }
}

@Composable
internal fun AgentProcessMessageRow(
    row: ConversationRow.Process,
    isFirstRow: Boolean,
    followsUser: Boolean,
    projectBasePath: String?,
    anchors: TurnFooterAnchors,
    anchorItemsById: Map<String, ConversationItem>,
    ownerThread: ConversationThread,
    promptByAnchor: Map<String, ConversationItem.User>,
    promptOrdinalById: Map<String, Int>,
    turnChangesByPromptOrdinal: Map<Int, TurnChangeSnapshot>,
    turnChangesExpanded: MutableMap<String, Boolean>,
    completionBanners: Map<Int, List<ConversationItem>>,
    turnSummarySlots: Map<Int, List<ConversationItem>>,
    card: Color,
    muted: Color,
    accent: Color,
    conversationBackground: Color,
    controller: SessionController,
    onOpenFile: (ToolFileLocation) -> Unit,
    preserveScroll: ((() -> Unit) -> Unit),
    onOpenUrl: (String) -> Unit,
    onOpenPanelView: (PanelTabType, String?) -> Unit,
    liftedOverlayIds: MutableMap<String, Boolean>,
    groupBringIntoViewRequesters: MutableMap<String, BringIntoViewRequester>,
    onContentLayoutChanged: () -> Unit,
    allowMessageFork: Boolean = true,
) {
    val activityGroups = row.activityGroups
    val finalBodies = row.finalBodies
    val terminalStatus = remember(row.groups, anchors) {
        row.groups.asReversed().firstNotNullOfOrNull { indexed ->
            anchors.terminalStatusByAnchorId[indexed.group.parent.id]
        }
    }
    val durationMs = remember(row.groups, anchors) {
        row.groups.firstNotNullOfOrNull { indexed ->
            anchors.turnDurationByAnchorId[indexed.group.parent.id]?.takeIf { it > 0 }
        }
    }
    val durationText = durationMs?.let {
        MyMessageBundle.message(
            "session.turn.duration.label",
            MessageTimeFormatter.formatDuration(it),
        )
    }
    val processItems = remember(activityGroups) {
        activityGroups.flatMap { indexed ->
            listOf(indexed.group.parent) + indexed.group.children
        }
    }
    val headerText = durationText ?: MyMessageBundle.message("session.process.activity")
    val rowKey = row.activityRowId ?: row.id
    val expanded = controller.expandedTools[rowKey] ?: processStartsExpanded(terminalStatus)
    val hasVisibleActivity = processHasVisibleActivity(activityGroups)
    val sections = remember(activityGroups, expanded) {
        if (expanded) agentProcessSections(activityGroups) else emptyList()
    }
    val outerSlotPlacement = activitySlotPlacement(
        groups = activityGroups,
        expanded = expanded && hasVisibleActivity,
    )
    val footerGroup = remember(row.groups, anchors, anchorItemsById) {
        processFooterAnchor(row, anchors, anchorItemsById)
    }
    val hasCompletionBanners = remember(row.groups, completionBanners) {
        row.groups.any { completionBanners.containsKey(it.index) }
    }
    val firstGroupId = row.groups.first().group.parent.id

    Box(
        Modifier
            .fillMaxWidth()
            .onSizeChanged { onContentLayoutChanged() }
            .zIndex(if (liftedOverlayIds[firstGroupId] == true) 1f else 0f)
            .padding(
                start = DevEcoTheme.messageHorizontalPadding.dp,
                end = DevEcoTheme.messageHorizontalPadding.dp,
                top = when {
                    isFirstRow -> DevEcoTheme.firstMessageTop.dp
                    followsUser -> DevEcoTheme.replyTopSpacing.dp
                    else -> DevEcoTheme.turnNodeTop.dp
                },
                bottom = if (hasCompletionBanners) 0.dp else DevEcoTheme.nodePadding.dp,
            ),
    ) {
        Column(Modifier.fillMaxWidth()) {
            if (hasVisibleActivity) {
                AgentProcessItem(
                    header = {
                        AgentProcessTextHeader(headerText, muted)
                    },
                    expanded = expanded,
                    muted = muted,
                    onToggle = {
                        preserveScroll { controller.expandedTools[rowKey] = !expanded }
                    },
                    debugItemCount = processItems.size,
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        val groupContent: @Composable (IndexedMessageGroup) -> Unit = { indexed ->
                            GroupBringIntoView(
                                parentId = indexed.group.parent.id,
                                requesters = groupBringIntoViewRequesters,
                            ) {
                                ConversationGroupBody(
                                    group = indexed.group,
                                    ownerThread = ownerThread,
                                    card = card,
                                    muted = muted,
                                    accent = accent,
                                    conversationBackground = conversationBackground,
                                    expandedThoughts = controller.expandedThoughts,
                                    expandedTools = controller.expandedTools,
                                    onOpenFile = onOpenFile,
                                    preserveScroll = preserveScroll,
                                    onOpenUrl = onOpenUrl,
                                    controller = controller,
                                    onOverlayLift = { lifted ->
                                        liftedOverlayIds[indexed.group.parent.id] = lifted
                                    },
                                    onOpenSubagentDetails = {
                                        onOpenPanelView(
                                            PanelTabType.SUBAGENTS,
                                            ownerThread.subagentChildId(it),
                                        )
                                    },
                                )
                            }
                        }
                        sections.forEachIndexed { sectionIndex, section ->
                            if (sectionIndex > 0) {
                                Spacer(
                                    Modifier.height(
                                        (DevEcoTheme.nodeGap + 2 * DevEcoTheme.nodePadding).dp,
                                    ),
                                )
                            }
                            when (section) {
                                is AgentProcessSection.Group -> key(section.group.group.parent.id) {
                                    groupContent(section.group)
                                    AgentGroupSlots(
                                        groups = listOf(section.group),
                                        firstTop = completionBannerFirstTop(section.group.group.parent),
                                        ownerThread = ownerThread,
                                        completionBanners = completionBanners,
                                        turnSummarySlots = turnSummarySlots,
                                        onOpenPanelView = onOpenPanelView,
                                    )
                                }

                                is AgentProcessSection.Batch -> key(section.groups.first().group.parent.id) {
                                    val batchKey = activityBatchKey(section.groups)
                                    val batchExpanded = controller.expandedTools[batchKey] ?: false
                                    val batchSlotPlacement = activitySlotPlacement(
                                        section.groups,
                                        batchExpanded,
                                    )
                                    ActivityBatchItem(
                                        groups = section.groups,
                                        expanded = batchExpanded,
                                        muted = muted,
                                        onToggle = {
                                            preserveScroll {
                                                controller.expandedTools[batchKey] = !batchExpanded
                                            }
                                        },
                                        debugItemCount = section.groups.sumOf {
                                            it.group.children.size + 1
                                        },
                                        findItemId = batchKey,
                                    ) {
                                        Column(Modifier.fillMaxWidth()) {
                                            batchSlotPlacement.inline.forEachIndexed { toolIndex, indexed ->
                                                if (toolIndex > 0) {
                                                    Spacer(
                                                        Modifier.height(
                                                            (
                                                                DevEcoTheme.nodeGap +
                                                                    2 * DevEcoTheme.nodePadding
                                                                ).dp,
                                                        ),
                                                    )
                                                }
                                                key(indexed.group.parent.id) {
                                                    groupContent(indexed)
                                                    AgentGroupSlots(
                                                        groups = listOf(indexed),
                                                        firstTop = completionBannerFirstTop(indexed.group.parent),
                                                        ownerThread = ownerThread,
                                                        completionBanners = completionBanners,
                                                        turnSummarySlots = turnSummarySlots,
                                                        onOpenPanelView = onOpenPanelView,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    AgentGroupSlots(
                                        groups = batchSlotPlacement.afterFold,
                                        ownerThread = ownerThread,
                                        completionBanners = completionBanners,
                                        turnSummarySlots = turnSummarySlots,
                                        onOpenPanelView = onOpenPanelView,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            AgentGroupSlots(
                groups = outerSlotPlacement.afterFold,
                ownerThread = ownerThread,
                completionBanners = completionBanners,
                turnSummarySlots = turnSummarySlots,
                onOpenPanelView = onOpenPanelView,
            )
            finalBodies.forEachIndexed { bodyIndex, indexed ->
                val topPadding = when {
                    bodyIndex > 0 -> DevEcoTheme.nodeGap + 2 * DevEcoTheme.nodePadding
                    hasVisibleActivity -> DevEcoTheme.turnNodeTop
                    else -> 0
                }
                if (topPadding > 0) Spacer(Modifier.height(topPadding.dp))
                GroupBringIntoView(
                    parentId = indexed.group.parent.id,
                    requesters = groupBringIntoViewRequesters,
                ) {
                    ConversationGroupBody(
                        group = indexed.group,
                        ownerThread = ownerThread,
                        card = card,
                        muted = muted,
                        accent = accent,
                        conversationBackground = conversationBackground,
                        expandedThoughts = controller.expandedThoughts,
                        expandedTools = controller.expandedTools,
                        onOpenFile = onOpenFile,
                        preserveScroll = preserveScroll,
                        onOpenUrl = onOpenUrl,
                        controller = controller,
                        onOverlayLift = { lifted ->
                            liftedOverlayIds[indexed.group.parent.id] = lifted
                        },
                        onOpenSubagentDetails = {
                            onOpenPanelView(
                                PanelTabType.SUBAGENTS,
                                ownerThread.subagentChildId(it),
                            )
                        },
                    )
                }
                AgentGroupSlots(
                    groups = listOf(indexed),
                    firstTop = completionBannerFirstTop(indexed.group.parent),
                    ownerThread = ownerThread,
                    completionBanners = completionBanners,
                    turnSummarySlots = turnSummarySlots,
                    onOpenPanelView = onOpenPanelView,
                )
            }
            footerGroup?.let { indexed ->
                val group = indexed.group
                val footerAgent = anchors.agentByAnchorId[group.parent.id]
                    ?.let(anchorItemsById::get) as? ConversationItem.Assistant.Text
                val promptItem = promptByAnchor[group.parent.id]
                val changeSnapshot = promptItem?.id
                    ?.let(promptOrdinalById::get)
                    ?.let(turnChangesByPromptOrdinal::get)
                ProvideSessionFindItem(group.parent.id) {
                    TurnFooter(
                        item = footerAgent,
                        controller = controller,
                        status = anchors.terminalStatusByAnchorId[group.parent.id],
                        muted = muted,
                        modifier = Modifier.padding(top = DevEcoTheme.actionRowGap.dp),
                        turnChanges = changeSnapshot?.changes.orEmpty(),
                        basePath = projectBasePath,
                        onFork = if (allowMessageFork) {
                            promptItem?.let {
                                { controller.forkFromPrompt(it) }
                            }
                        } else {
                            null
                        },
                        onUndoChanges = promptItem?.takeIf {
                            !changeSnapshot?.changes.isNullOrEmpty()
                        }?.let {
                            {
                                controller.undoTurnChanges(it, changeSnapshot?.changes.orEmpty())
                            }
                        },
                        onRedoChanges = promptItem?.takeIf {
                            changeSnapshot?.undone == true &&
                                !changeSnapshot.changes.isNullOrEmpty()
                        }?.let {
                            { controller.redoTurnChanges(it) }
                        },
                        undoInProgress = promptItem?.id?.let(controller.undoingTurnPromptIds::contains) == true,
                        redoInProgress = promptItem?.id?.let(controller.undoingTurnPromptIds::contains) == true,
                        turnChangeUndone = changeSnapshot?.undone == true,
                        turnChangeError = promptItem?.id?.let(controller.turnChangeErrors::get),
                        onOpenChanges = { path -> onOpenPanelView(PanelTabType.CHANGES, path) },
                        onOpenUrl = onOpenUrl,
                        turnChangesExpanded = promptItem?.id?.let(turnChangesExpanded::get) == true,
                        onToggleTurnChangesExpanded = promptItem?.id?.let { id ->
                            {
                                turnChangesExpanded[id] = turnChangesExpanded[id] != true
                            }
                        },
                        selectionAnchorId = group.parent.id,
                    )
                }
            }
        }
    }
}

@Composable
internal fun GroupBringIntoView(
    parentId: String,
    requesters: MutableMap<String, BringIntoViewRequester>,
    content: @Composable () -> Unit,
) {
    val requester = remember(parentId) { BringIntoViewRequester() }
    DisposableEffect(parentId, requester) {
        requesters[parentId] = requester
        onDispose {
            if (requesters[parentId] === requester) requesters.remove(parentId)
        }
    }
    Box(Modifier.fillMaxWidth().bringIntoViewRequester(requester)) {
        content()
    }
}

@Composable
private fun AgentGroupSlots(
    groups: List<IndexedMessageGroup>,
    firstTop: Int = SubagentCompletionSpacing.AFTER_MODULE,
    ownerThread: ConversationThread,
    completionBanners: Map<Int, List<ConversationItem>>,
    turnSummarySlots: Map<Int, List<ConversationItem>>,
    onOpenPanelView: (PanelTabType, String?) -> Unit,
) {
    val cardSpacings = completionCardSpacings(
        completionBanners = completionBanners,
        groupIndices = groups.map { it.index },
        firstTop = firstTop,
    )
    groups.forEach { indexed ->
        completionBanners[indexed.index]?.let { banners ->
            banners.forEachIndexed { bannerIndex, bannerItem ->
                val spacing = cardSpacings[indexed.index to bannerIndex] ?: return@forEachIndexed
                SubagentCompletionCard(
                    item = bannerItem,
                    ordinal = ownerThread.subagentOrdinal(bannerItem),
                    onClick = {
                        onOpenPanelView(
                            PanelTabType.SUBAGENTS,
                            ownerThread.subagentChildId(bannerItem),
                        )
                    },
                    modifier = Modifier.padding(
                        top = spacing.top.dp,
                        bottom = spacing.bottom.dp,
                    ),
                )
            }
        }
        turnSummarySlots[indexed.index]?.let { members ->
            SubagentSummaryRow(
                ordinals = members.map(ownerThread::subagentOrdinal),
                onClick = {
                    onOpenPanelView(PanelTabType.SUBAGENTS, null)
                },
                modifier = Modifier.padding(top = 20.dp),
                selectionAnchorId = indexed.group.parent.id,
            )
        }
    }
}
