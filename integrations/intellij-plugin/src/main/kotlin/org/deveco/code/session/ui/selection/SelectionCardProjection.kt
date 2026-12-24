package org.deveco.code.session.ui.selection

import com.agentclientprotocol.model.ToolCallStatus
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.IndexedMessageGroup
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.TurnFooterAnchors
import org.deveco.code.session.model.conversation.displayPath
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.model.isCreditExhaustedError
import org.deveco.code.session.model.isCreditExhaustedItem
import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.panel.panelPath
import org.deveco.code.session.ui.messages.FileTreeParser
import org.deveco.code.session.ui.messages.SubagentState
import org.deveco.code.session.ui.messages.allSubagentsSettled
import org.deveco.code.session.ui.messages.subagentCardTitle
import org.deveco.code.session.ui.messages.subagentCountText
import org.deveco.code.session.ui.messages.tool.BashToolModel
import org.deveco.code.session.ui.messages.tool.EditToolModel
import org.deveco.code.session.ui.messages.tool.GenericToolModel
import org.deveco.code.session.ui.messages.tool.GlobToolModel
import org.deveco.code.session.ui.messages.tool.GrepToolModel
import org.deveco.code.session.ui.messages.tool.SubagentToolModel
import org.deveco.code.session.ui.messages.tool.SwitchCwdToolModel
import org.deveco.code.session.ui.messages.tool.WebFetchToolModel
import org.deveco.code.session.ui.messages.tool.chatSessionTitle
import org.deveco.code.session.ui.messages.tool.isListChatSessionsTool
import org.deveco.code.session.ui.messages.turnChangesTitle
import org.deveco.code.session.ui.messages.visibleTurnChanges

internal fun projectGroupCards(
    group: MessageGroup,
    options: SelectionBuildOptions,
    inputs: SelectionCardInputs,
): List<SelectionBlock> {
    val parent = group.parent
    return when (parent) {
        is ConversationItem.Assistant.Thought ->
            thoughts(parent.id, group.displayText ?: parent.text, options.expandedThoughts[parent.id] == true)

        is ConversationItem.Assistant.Text ->
            if (parent.text.isBlank()) {
                group.children.flatMap { child -> projectSingleCard(child, options, inputs) }
            } else {
                emptyList()
            }

        is ToolItem ->
            if (parent is ConversationItem.Assistant.ToolItem.Subagent) {
                subagentMemberBlocks(group, options.expandedTools, inputs.texts.subagentTitleOf)
            } else {
                buildList {
                    addAll(toolBlocks(parent, options, inputs.texts))
                    if (toolBodyExpanded(parent.id, options.expandedTools)) {
                        group.children.forEach { child -> addToolChild(child) }
                    }
                }
            }

        is ConversationItem.System -> systemBlocks(parent)

        is ConversationItem.User -> emptyList()
    }
}
private fun MutableList<SelectionBlock>.addToolChild(child: ConversationItem) {
    when (child) {
        is ConversationItem.Assistant.Thought -> thoughtBodyBlock(child.id, child.text)?.let { add(it) }
        is ToolItem -> addAll(toolChildBlocks(child))
        else -> Unit
    }
}
internal fun projectSingleCard(
    item: ConversationItem,
    options: SelectionBuildOptions,
    inputs: SelectionCardInputs,
): List<SelectionBlock> = when (item) {
    is ConversationItem.Assistant.Thought -> thoughts(item.id, item.text, options.expandedThoughts[item.id] == true)
    is ToolItem -> toolBlocks(item, options, inputs.texts)
    is ConversationItem.System -> systemBlocks(item)
    else -> emptyList()
}

private fun thoughts(id: String, text: String, expanded: Boolean): List<SelectionBlock> =
    if (expanded) listOfNotNull(thoughtBodyBlock(id, text)) else emptyList()

internal fun thoughtBodyBlock(id: String, text: String): SelectionBlock? {
    val trimmed = text.trimEnd()
    return if (trimmed.isBlank()) {
        null
    } else {
        SelectionBlock.text(thoughtBodyKey(id), id, trimmed, textMap = trimEndTextMap(text, trimmed))
    }
}
internal fun systemBlocks(item: ConversationItem.System): List<SelectionBlock> {
    if (item.compactionDivider || isCreditExhaustedItem(item) || item.internalOnly) return emptyList()
    val title = item.title.trimEnd().takeIf { it.isNotBlank() }
    val text = item.text.trimEnd().takeIf { it.isNotBlank() }
    return buildList {
        if (title != null) {
            add(
                SelectionBlock.text(
                    systemTitleKey(item.id),
                    item.id,
                    title,
                    textMap = trimEndTextMap(item.title, title),
                ),
            )
        }
        if (text != null) {
            val join = if (title != null) SelectionJoin.NEWLINE else SelectionJoin.BLOCK
            add(
                SelectionBlock.text(
                    systemTextKey(item.id),
                    item.id,
                    text,
                    join,
                    textMap = trimEndTextMap(item.text, text),
                ),
            )
        }
    }
}
private fun MessageGroup.subagentMembers(): List<ConversationItem> =
    listOf(parent) + children.filter { it.toolCall() is ConversationItem.Assistant.ToolItem.Subagent }

internal fun subagentMemberBlocks(
    group: MessageGroup,
    expandedTools: Map<String, Boolean>,
    titleOf: (ConversationItem) -> String,
): List<SelectionBlock> {
    if (group.parent.toolCall() !is ConversationItem.Assistant.ToolItem.Subagent) return emptyList()
    if (!toolBodyExpanded("subagents:${group.parent.id}", expandedTools)) return emptyList()
    return group.subagentMembers().mapNotNull { member ->
        val rawTitle = titleOf(member)
        val title = rawTitle.trimEnd()
        if (title.isBlank()) return@mapNotNull null
        SelectionBlock.text(
            key = subagentTitleKey(member.id),
            messageId = member.id,
            text = title,
            textMap = trimEndTextMap(rawTitle, title),
        )
    }
}

internal fun toolBodyExpanded(id: String, expandedTools: Map<String, Boolean>): Boolean = expandedTools[id] == true

internal fun toolBlocks(
    item: ToolItem,
    options: SelectionBuildOptions,
    texts: SelectionCardTexts,
): List<SelectionBlock> {
    val toolStatus = item.status()
    val running = toolStatus == ToolCallStatus.PENDING || toolStatus == ToolCallStatus.IN_PROGRESS
    val failed = toolStatus == ToolCallStatus.FAILED
    val chatSessionRef = AcpToolInputParser.chatSessionRef(item.rawInput(), item.rawOutput())
    if (chatSessionRef != null) {
        val title = chatSessionTitle(item, chatSessionRef) ?: return emptyList()
        val parts = chatSessionTitleParts(
            action = texts.chatSessionActionOf(running, failed),
            title = title,
            status = texts.chatSessionStatusOf(chatSessionRef.status),
        )
        val map = chatSessionTitleTextMap(parts)
        return listOf(SelectionBlock.text(chatSessionTitleKey(item.id), item.id, title, textMap = map))
    }
    if (isListChatSessionsTool(item)) return emptyList()
    if (!toolBodyExpanded(item.id, options.expandedTools)) return emptyList()
    val toolName = item.name()
    return when (toolName?.lowercase()) {
        "read", "edit", "write" -> emptyList()
        "apply_patch", "patch" -> fileRowBlocks(item, EditToolModel(item).rows.map { it.path })
        "bash", "shell", "pwsh", "powershell", "cmd" -> bashBlocks(item)
        "grep" -> outputBlock(item, GrepToolModel(item).hit, granularity = SelectionGranularity.ROW)
        "glob" -> globBlocks(item)
        "task" -> outputBlock(item, SubagentToolModel(item).body)
        "webfetch" -> outputBlock(item, WebFetchToolModel(item).text)
        "switch_cwd" -> outputBlock(item, SwitchCwdToolModel(item).text)
        "question", "ask" -> outputBlock(item, item.outputText.trim())
        else -> outputBlock(item, GenericToolModel(item, toolName).output)
    }
}

internal fun toolChildBlocks(item: ToolItem): List<SelectionBlock> {
    val path = item.displayPath()
    if (path != null && (FileTreeParser.isFilePath(path) || FileTreeParser.isDirectoryPath(path))) {
        val block = SelectionBlock.text(childPathKey(item.id), item.id, FileTreeParser.normalizePath(path))
        return listOf(block.copy(granularity = SelectionGranularity.ROW))
    }
    val rawText = item.text
    val text = rawText.trimEnd().takeIf { it.isNotBlank() } ?: return emptyList()
    return listOf(
        SelectionBlock.text(
            key = childTextKey(item.id),
            messageId = item.id,
            text = text,
            textMap = trimEndTextMap(rawText, text),
        ),
    )
}

private fun bashBlocks(item: ToolItem): List<SelectionBlock> {
    val model = BashToolModel(item)
    val command = model.command
    val join = if (command != null) SelectionJoin.NEWLINE else SelectionJoin.BLOCK
    return buildList {
        if (command != null) {
            val map = bashCommandTextMap(command.length)
            val block = SelectionBlock.text(toolCommandKey(item.id), item.id, command, textMap = map)
            add(block.copy(granularity = SelectionGranularity.ROW))
        }
        addAll(outputBlock(item, model.output, join, SelectionGranularity.ROW))
    }
}

private fun globBlocks(item: ToolItem): List<SelectionBlock> {
    val model = GlobToolModel(item)
    return if (model.paths.isNotEmpty()) {
        fileRowBlocks(item, model.paths.map(FileTreeParser::normalizePath))
    } else {
        outputBlock(item, model.text, granularity = SelectionGranularity.ROW)
    }
}

private fun fileRowBlocks(item: ToolItem, paths: List<String>): List<SelectionBlock> {
    if (paths.isEmpty()) return emptyList()
    return paths.mapIndexed { index, path ->
        val join = if (index == 0) SelectionJoin.BLOCK else SelectionJoin.NEWLINE
        val trimmed = path.trimEnd()
        SelectionBlock.text(
            toolFileKey(item.id, index),
            item.id,
            trimmed,
            join,
            textMap = trimEndTextMap(path, trimmed),
        ).copy(granularity = SelectionGranularity.ROW)
    }
}

private fun outputBlock(
    item: ToolItem,
    rawText: String?,
    join: SelectionJoin = SelectionJoin.BLOCK,
    granularity: SelectionGranularity = SelectionGranularity.CHARACTER,
): List<SelectionBlock> {
    if (rawText == null) return emptyList()
    val text = rawText.trimEnd().takeIf { it.isNotBlank() } ?: return emptyList()
    val block = SelectionBlock.text(
        key = toolOutputKey(item.id),
        messageId = item.id,
        text = text,
        join = join,
        textMap = trimEndTextMap(rawText, text),
    )
    return listOf(block.copy(granularity = granularity))
}

internal fun completionBannerBlocks(
    banners: List<ConversationItem>,
    titleOf: (ConversationItem) -> String,
): List<SelectionBlock> = banners.mapNotNull { item ->
    val rawTitle = titleOf(item)
    val title = rawTitle.trimEnd()
    if (title.isBlank()) return@mapNotNull null
    SelectionBlock.text(
        key = completionTitleKey(item.id),
        messageId = item.id,
        text = title,
        textMap = trimEndTextMap(rawTitle, title),
    )
}

internal fun turnSummaryBlock(anchorId: String, memberCount: Int, countTextOf: (Int) -> String): SelectionBlock? {
    if (memberCount <= 0) return null
    val rawText = countTextOf(memberCount)
    val text = rawText.trimEnd()
    return text.takeIf { it.isNotBlank() }
        ?.let {
            SelectionBlock.text(
                key = turnSummaryKey(anchorId),
                messageId = anchorId,
                text = it,
                textMap = trimEndTextMap(rawText, it),
            )
        }
}

internal fun turnFooterBlocks(
    anchorId: String,
    input: TurnFooterSelectionInput,
    turnChangesExpanded: Map<String, Boolean>,
    changeCardTitleOf: (Int) -> String,
    renderedTextOf: (String) -> String?,
): List<SelectionBlock> = buildList {
    input.errorText?.let { rawError ->
        val error = rawError.trimEnd()
        if (error.isNotBlank()) {
            add(
                SelectionBlock.text(
                    turnErrorKey(anchorId),
                    anchorId,
                    error,
                    textMap = trimEndTextMap(rawError, error),
                ),
            )
        }
    }
    if (input.changes.isNotEmpty()) {
        val rawTitle = changeCardTitleOf(input.changes.size)
        val title = rawTitle.trimEnd()
        if (title.isNotBlank()) {
            add(
                SelectionBlock.text(
                    turnChangesTitleKey(anchorId),
                    anchorId,
                    title,
                    textMap = trimEndTextMap(rawTitle, title),
                ),
            )
        }
        input.changeError?.let { rawChangeError ->
            val changeError = rawChangeError.trimEnd()
            if (changeError.isNotBlank()) {
                add(
                    SelectionBlock.text(
                        turnChangesErrorKey(anchorId),
                        anchorId,
                        changeError,
                        SelectionJoin.NEWLINE,
                        textMap = trimEndTextMap(rawChangeError, changeError),
                    ),
                )
            }
        }
        val expanded = input.promptId?.let(turnChangesExpanded::get) == true
        visibleTurnChanges(input.changes, expanded).forEachIndexed { index, change ->
            val blockKey = turnChangesFileKey(anchorId, index)
            val path = panelPath(input.basePath, change.path)
            if (path.isBlank()) return@forEachIndexed
            val map = middleEllipsisTextMap(renderedTextOf(blockKey) ?: path, path)
            val block = SelectionBlock.text(blockKey, anchorId, path, SelectionJoin.NEWLINE, textMap = map)
            add(block.copy(granularity = SelectionGranularity.ROW))
        }
    }
}

internal data class TurnFooterSelectionInput(
    val errorText: String?,
    val changes: List<ChangeEntry>,
    val changeError: String?,
    val basePath: String?,
    val promptId: String?,
)

internal data class SelectionCardTexts(
    val subagentTitleOf: (ConversationItem) -> String = ::subagentCardTitle,
    val summaryCountTextOf: (Int) -> String = ::subagentCountText,
    val changeCardTitleOf: (Int) -> String = ::turnChangesTitle,
    val chatSessionActionOf: (running: Boolean, failed: Boolean) -> String = { running, failed ->
        if (running) {
            "Reading chat session"
        } else if (failed) {
            "Failed to read chat session"
        } else {
            "Read chat session"
        }
    },
    val chatSessionStatusOf: (String?) -> String? = { status ->
        when (status) {
            "interrupted" -> "Paused"
            "running" -> "Running"
            "completed" -> "Completed"
            "failed" -> "Failed"
            else -> null
        }
    },
)

internal data class SelectionCardInputs(
    val turnChangesExpanded: Map<String, Boolean> = emptyMap(),
    val completionBanners: Map<Int, List<ConversationItem>> = emptyMap(),
    val turnSummarySlots: Map<Int, List<ConversationItem>> = emptyMap(),
    val turnFooters: Map<String, TurnFooterSelectionInput> = emptyMap(),
    val texts: SelectionCardTexts = SelectionCardTexts(),
)

internal sealed interface SelectionDecorationSlot {
    data class Banners(val items: List<ConversationItem>) : SelectionDecorationSlot

    data class Summary(val anchorId: String, val members: List<ConversationItem>) : SelectionDecorationSlot
}

/** End-of-turn summary slots for subagents dispatched since the last user message, shown once all settle; unsettled subagents carry forward. */
internal fun turnSummarySlots(
    groups: List<MessageGroup>,
    anchors: TurnFooterAnchors,
    anchorItemsById: Map<String, ConversationItem>,
    stateOf: (ConversationItem) -> SubagentState,
): Map<Int, List<ConversationItem>> {
    val slots = mutableMapOf<Int, List<ConversationItem>>()
    var current = mutableListOf<ConversationItem>()
    groups.forEachIndexed { index, group ->
        if (group.parent is ConversationItem.User) {
            if (allSubagentsSettled(current.map(stateOf))) {
                current = mutableListOf()
            }
        } else if (group.parent.toolCall() is ConversationItem.Assistant.ToolItem.Subagent) {
            current += group.subagentMembers()
        }
        val footerAgent = anchors.agentByAnchorId[group.parent.id]?.let(anchorItemsById::get)
        val isAnchor = anchors.terminalStatusByAnchorId.containsKey(group.parent.id) ||
            (footerAgent as? ConversationItem.Assistant.Text)?.isComplete == true
        if (isAnchor && allSubagentsSettled(current.map(stateOf))) {
            slots[index] = current.toList()
            current = mutableListOf()
        }
    }
    return slots
}

internal fun turnFooterSelectionInput(
    anchorId: String,
    anchors: TurnFooterAnchors,
    anchorItemsById: Map<String, ConversationItem>,
    promptByAnchor: Map<String, ConversationItem.User>,
    promptOrdinalById: Map<String, Int>,
    turnChangesByPromptOrdinal: Map<Int, TurnChangeSnapshot>,
    turnChangeErrorForPrompt: (String?) -> String?,
    basePath: String?,
): TurnFooterSelectionInput? {
    val status = anchors.terminalStatusByAnchorId[anchorId]
    val footerAgent = anchors.agentByAnchorId[anchorId]?.let(anchorItemsById::get) as? ConversationItem.Assistant.Text
    if (status == null && footerAgent?.isComplete != true) return null

    val promptItem = promptByAnchor[anchorId]
    val snapshot = promptItem?.id?.let(promptOrdinalById::get)?.let(turnChangesByPromptOrdinal::get)
    val changes = snapshot?.changes.orEmpty()
    return TurnFooterSelectionInput(
        errorText = status?.errorText?.takeIf { it.isNotBlank() }
            ?.takeIf { !isCreditExhaustedError(it, status.creditExhausted) },
        changes = changes,
        changeError = if (changes.isEmpty()) {
            null
        } else {
            turnChangeErrorForPrompt(promptItem?.id)?.takeIf { it.isNotBlank() }
        },
        basePath = basePath,
        promptId = promptItem?.id,
    )
}

internal fun selectionTurnFooters(
    groups: List<MessageGroup>,
    anchors: TurnFooterAnchors,
    anchorItemsById: Map<String, ConversationItem>,
    promptByAnchor: Map<String, ConversationItem.User>,
    promptOrdinalById: Map<String, Int>,
    turnChangesByPromptOrdinal: Map<Int, TurnChangeSnapshot>,
    turnChangeErrorForPrompt: (String?) -> String?,
    basePath: String?,
): Map<String, TurnFooterSelectionInput> = buildMap {
    groups.forEach { group ->
        val anchorId = group.parent.id
        turnFooterSelectionInput(
            anchorId,
            anchors,
            anchorItemsById,
            promptByAnchor,
            promptOrdinalById,
            turnChangesByPromptOrdinal,
            turnChangeErrorForPrompt,
            basePath,
        )?.let { put(anchorId, it) }
    }
}

internal fun firstFooterAnchor(
    groups: List<IndexedMessageGroup>,
    isAnchor: (String) -> Boolean,
): IndexedMessageGroup? = groups.asReversed().firstOrNull { indexed -> isAnchor(indexed.group.parent.id) }

internal fun processFooterAnchor(
    row: ConversationRow.Process,
    anchors: TurnFooterAnchors,
    anchorItemsById: Map<String, ConversationItem>,
): IndexedMessageGroup? = firstFooterAnchor(row.groups) { anchorId ->
    anchors.terminalStatusByAnchorId.containsKey(anchorId) ||
        (anchors.agentByAnchorId[anchorId]?.let(anchorItemsById::get) as? ConversationItem.Assistant.Text)
            ?.isComplete == true
}

internal fun groupDecorationSlots(
    indexed: IndexedMessageGroup,
    inputs: SelectionCardInputs,
): List<SelectionDecorationSlot> = buildList {
    inputs.completionBanners[indexed.index]?.takeIf { it.isNotEmpty() }
        ?.let { add(SelectionDecorationSlot.Banners(it)) }
    inputs.turnSummarySlots[indexed.index]
        ?.let { add(SelectionDecorationSlot.Summary(indexed.group.parent.id, it)) }
}
