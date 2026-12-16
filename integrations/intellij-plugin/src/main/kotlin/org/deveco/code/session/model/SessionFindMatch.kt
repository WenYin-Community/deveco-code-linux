package org.deveco.code.session.model

import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.IndexedMessageGroup
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.promptName
import org.deveco.code.session.ui.AgentProcessSection
import org.deveco.code.session.ui.activityBatchKey
import org.deveco.code.session.ui.agentProcessSections
import org.deveco.code.session.ui.findHighlightRanges
import org.deveco.code.session.ui.markdown.MarkdownRunOrdinals
import org.deveco.code.session.ui.messages.COMPACTION_DIVIDER_LABEL
import org.deveco.code.session.ui.messages.FileTreeParser
import org.deveco.code.session.ui.messages.displayHeaderText
import org.deveco.code.session.ui.messages.parseMarkdownDocumentBlocks
import org.deveco.code.session.ui.messages.subagentCardTitle
import org.deveco.code.session.ui.messages.tool.BashToolModel
import org.deveco.code.session.ui.messages.tool.EditToolModel
import org.deveco.code.session.ui.messages.tool.GenericToolModel
import org.deveco.code.session.ui.messages.tool.GlobToolModel
import org.deveco.code.session.ui.messages.tool.GrepToolModel
import org.deveco.code.session.ui.messages.tool.ReadToolModel
import org.deveco.code.session.ui.messages.tool.SubagentToolModel
import org.deveco.code.session.ui.messages.tool.SwitchCwdToolModel
import org.deveco.code.session.ui.messages.tool.WebFetchToolModel
import org.deveco.code.session.ui.messages.tool.isListChatSessionsTool
import org.deveco.code.session.ui.messages.tool.toolCallPresentation
import org.deveco.code.session.ui.messages.userCommandChip
import kotlin.math.abs

/** Hard cap on hits per scan, so a one-character query in a long transcript cannot stall the scan. */
internal const val MAX_SESSION_FIND_HITS = 2000

/**
 * One occurrence of the query, not one row: [runKey] names the painted text run
 * inside the row and [ordinal] is the occurrence index inside that run. A painter
 * derives the same pair from its own text, so the counter, the current-hit
 * emphasis and the jump all address a single occurrence.
 */
internal data class SessionFindMatch(val groupIndex: Int, val itemId: String, val runKey: String, val ordinal: Int)

/** One painted text run of a row, in the order the page paints it. */
internal data class SessionFindRun(val key: String, val text: String)

/**
 * The content side of a scan. It is held as one value so the screen can debounce
 * it: typing rescans at once, while a stream of chunks or an expand settles
 * first.
 */
internal data class SessionFindContent(
    val rows: List<ConversationRow>,
    val expandedThoughts: Map<String, Boolean>,
    val expandedTools: Map<String, Boolean>,
    val commands: List<CommandChoice>,
    val defaultExpandedProcesses: Set<String> = emptySet(),
    val inheritedActivityExpansion: Map<String, Boolean> = emptyMap(),
    val expandedMarkdownDetails: Map<String, Boolean> = emptyMap(),
    val decorations: List<SessionFindDecoration> = emptyList(),
)

/** A text run owned by a row decoration instead of a message group. */
internal data class SessionFindDecoration(val groupIndex: Int, val itemId: String, val runs: List<SessionFindRun>)

internal const val SESSION_FIND_USER_BODY_RUN = "user.body"
internal const val SESSION_FIND_USER_COMMAND_RUN = "user.command"
internal const val SESSION_FIND_USER_ATTACHMENT_RUN = "user.attachment"
internal const val SESSION_FIND_USER_FILE_RUN = "user.file"
internal const val SESSION_FIND_SYSTEM_TITLE_RUN = "system.title"
internal const val SESSION_FIND_SYSTEM_TEXT_RUN = "system.text"
internal const val SESSION_FIND_SYSTEM_CREDIT_RUN = "system.credit"
internal const val SESSION_FIND_TOOL_DETAIL_RUN = "tool.detail"
internal const val SESSION_FIND_TOOL_FAILURE_RUN = "tool.failure"
internal const val SESSION_FIND_TOOL_BODY_RUN = "tool.body"
internal const val SESSION_FIND_TOOL_FILE_RUN = "tool.file"
internal const val SESSION_FIND_TOOL_ROW_RUN = "tool.row"
internal const val SESSION_FIND_SUBAGENT_RUN = "subagent"
internal const val SESSION_FIND_SUBAGENT_COMPLETION_RUN = "subagent.completion"
internal const val SESSION_FIND_THOUGHT_RUN = "thought"
internal const val SESSION_FIND_THOUGHT_HEADER_RUN = "thought.header"
internal const val SESSION_FIND_ACTIVITY_HEADER_RUN = "activity.header"
internal const val SESSION_FIND_TURN_CHANGE_RUN = "turn.change"
internal const val SESSION_FIND_TURN_ERROR_RUN = "turn.error"
internal const val SESSION_FIND_TURN_CREDIT_RUN = "turn.credit"
internal const val SESSION_FIND_TURN_CHANGE_ERROR_RUN = "turn.change.error"
internal const val SESSION_FIND_CHILD_TEXT_RUN = "child.text"
internal const val SESSION_FIND_CHILD_PATH_RUN = "child.path"

/** A markdown paragraph has no id, so a hit is addressed by the text that paragraph paints. */
internal const val SESSION_FIND_MARKDOWN_KEY_PREFIX = "md:"

internal fun sessionFindIndexedRun(prefix: String, index: Int): String = "$prefix.$index"

/**
 * The run key of a markdown paragraph. Whitespace paints no glyph, and two
 * identical paragraphs are otherwise indistinguishable, so the occurrence
 * ordinal among runs with the same text is part of the key. The scanner and
 * the painter both derive it from the same markdown block sequence.
 */
internal fun sessionFindRunKeyForMarkdown(text: String): String =
    SESSION_FIND_MARKDOWN_KEY_PREFIX + text.filterNot(Char::isWhitespace)

internal fun sessionFindRunKeyForMarkdown(text: String, ordinal: Int): String =
    sessionFindRunKeyForMarkdown(text) + "#" + ordinal

/**
 * The occurrence a rescan should keep: the same one when it survived, else the
 * nearest one in the same run, else the nearest one in the same row, else the
 * first hit. Streaming rewrites a paragraph's text, which changes its run key,
 * so the row alone still has to hold the current occurrence.
 */
internal fun sessionFindAnchorIndex(
    matches: List<SessionFindMatch>,
    itemId: String?,
    runKey: String?,
    ordinal: Int,
): Int {
    if (itemId == null || runKey == null) return 0
    matches.indexOfFirst { it.itemId == itemId && it.runKey == runKey && it.ordinal == ordinal }
        .takeIf { it >= 0 }
        ?.let { return it }
    matches
        .withIndex()
        .filter { it.value.itemId == itemId && it.value.runKey == runKey }
        .minByOrNull { abs(it.value.ordinal - ordinal) }
        ?.let { return it.index }
    return matches
        .withIndex()
        .filter { it.value.itemId == itemId }
        .minByOrNull { abs(it.value.ordinal - ordinal) }
        ?.index
        ?: 0
}

/**
 * Finds every occurrence of [query] in the *displayed* text, in list order.
 *
 * Only content the page currently paints can match: a collapsed reasoning block,
 * a collapsed tool body and a collapsed subagent block contribute nothing, so
 * every hit is visible and can be highlighted in place. [expandedThoughts] and
 * [expandedTools] are the session's live expansion maps, so expanding a block
 * makes its text searchable without any extra wiring.
 */
internal fun findSessionMatches(
    rows: List<ConversationRow>,
    query: String,
    expandedThoughts: Map<String, Boolean>,
    expandedTools: Map<String, Boolean>,
    commands: List<CommandChoice> = emptyList(),
    defaultExpandedProcesses: Set<String> = emptySet(),
    inheritedActivityExpansion: Map<String, Boolean> = emptyMap(),
    expandedMarkdownDetails: Map<String, Boolean> = emptyMap(),
    decorations: List<SessionFindDecoration> = emptyList(),
): List<SessionFindMatch> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    val matches = mutableListOf<SessionFindMatch>()
    val decorationsByGroup = decorations.groupBy { it.groupIndex }
    rows.forEach { row ->
        val visibleGroups = visibleFindGroups(
            row,
            expandedTools,
            defaultExpandedProcesses,
            inheritedActivityExpansion,
        )
        val visibleIndices = visibleGroups.mapTo(mutableSetOf()) { it.index }
        visibleGroups.forEach { indexed ->
            val usedKeys = mutableSetOf<String>()
            displayedRuns(
                indexed.group,
                expandedThoughts,
                expandedTools,
                commands,
                expandedMarkdownDetails,
            ).forEach runLoop@{ run ->
                // Markdown runs carry their paint ordinal and are unique. A
                // remaining duplicate key (two identical non-markdown runs)
                // cannot be addressed by a painter, so counting it would leave
                // n/N stuck on a hit that can never be highlighted or revealed.
                if (!usedKeys.add(run.key)) return@runLoop
                addRunMatches(matches, indexed.index, indexed.group.parent.id, run, needle)
                if (matches.size >= MAX_SESSION_FIND_HITS) return matches
            }
            addDecorationMatches(matches, decorationsByGroup[indexed.index].orEmpty(), needle)
            if (matches.size >= MAX_SESSION_FIND_HITS) return matches
        }
        // A folded row still paints the decorations docked outside its fold:
        // activity/batch headers, completion banners, footers and change cards.
        row.groups.forEach hiddenGroup@{ indexed ->
            if (indexed.index in visibleIndices) return@hiddenGroup
            addDecorationMatches(matches, decorationsByGroup[indexed.index].orEmpty(), needle)
            if (matches.size >= MAX_SESSION_FIND_HITS) return matches
        }
    }
    return matches
}

private fun addRunMatches(
    matches: MutableList<SessionFindMatch>,
    groupIndex: Int,
    itemId: String,
    run: SessionFindRun,
    needle: String,
) {
    findHighlightRanges(run.text, needle).forEachIndexed { ordinal, _ ->
        if (matches.size >= MAX_SESSION_FIND_HITS) return
        matches.add(SessionFindMatch(groupIndex, itemId, run.key, ordinal))
    }
}

private fun addDecorationMatches(
    matches: MutableList<SessionFindMatch>,
    decorations: List<SessionFindDecoration>,
    needle: String,
) {
    decorations.forEach { decoration ->
        val usedKeys = mutableSetOf<String>()
        decoration.runs.forEach { run ->
            if (!usedKeys.add(run.key)) return@forEach
            addRunMatches(matches, decoration.groupIndex, decoration.itemId, run, needle)
            if (matches.size >= MAX_SESSION_FIND_HITS) return
        }
    }
}

/**
 * Resolves row-level folds exactly as the list draws them. A collapsed process,
 * activity or batch header paints only a summary, which has no find painter, so
 * its child groups stay out of the scan until the user expands that fold.
 */
private fun visibleFindGroups(
    row: ConversationRow,
    expandedTools: Map<String, Boolean>,
    defaultExpandedProcesses: Set<String>,
    inheritedActivityExpansion: Map<String, Boolean>,
): List<IndexedMessageGroup> = when (row) {
    is ConversationRow.Item -> row.groups

    is ConversationRow.Activity ->
        if ((expandedTools[row.id] ?: inheritedActivityExpansion[row.id]) == true) {
            row.groups
        } else {
            emptyList()
        }

    is ConversationRow.Process -> buildList {
        val processKey = row.activityRowId ?: row.id
        if (expandedTools[processKey] ?: (processKey in defaultExpandedProcesses)) {
            agentProcessSections(row.activityGroups).forEach { section ->
                when (section) {
                    is AgentProcessSection.Group -> add(section.group)

                    is AgentProcessSection.Batch ->
                        if (expandedTools[activityBatchKey(section.groups)] == true) {
                            addAll(section.groups)
                        }
                }
            }
        }
        addAll(row.finalBodies)
    }
}

/** Text runs the message list currently paints for one row, mirroring its renderers. */
private fun displayedRuns(
    group: MessageGroup,
    expandedThoughts: Map<String, Boolean>,
    expandedTools: Map<String, Boolean>,
    commands: List<CommandChoice>,
    expandedMarkdownDetails: Map<String, Boolean>,
): List<SessionFindRun> = when (val parent = group.parent) {
    is ConversationItem.User ->
        if (parent.internalOnly) {
            emptyList()
        } else {
            userRuns(parent, commands)
        }

    // A blank reply never renders a row, so it can never match.
    is ConversationItem.Assistant.Text ->
        if (parent.text.isBlank()) {
            emptyList()
        } else {
            markdownRuns(
                parent.text,
                parent.state is AssistantContentState.Streaming,
                parent.id,
                expandedMarkdownDetails,
            )
        }

    // Consecutive reasoning items render as one body under the parent's header.
    is ConversationItem.Assistant.Thought -> {
        val text = group.displayText ?: parent.text
        when {
            text.isBlank() -> emptyList()

            expandedThoughts[parent.id] == true ->
                listOf(SessionFindRun(SESSION_FIND_THOUGHT_RUN, text))

            else -> listOf(
                SessionFindRun(
                    SESSION_FIND_THOUGHT_HEADER_RUN,
                    parent.displayHeaderText(expanded = false, text = text),
                ),
            )
        }
    }

    is ConversationItem.Assistant.ToolItem ->
        if (parent is ConversationItem.Assistant.ToolItem.Subagent) {
            subagentBlockRuns(group, expandedTools)
        } else {
            toolRuns(parent, expandedTools[parent.id] == true)
        }

    is ConversationItem.System -> systemRuns(parent)
}

/** The bubble paints attachments, file references, a command chip and then the body. */
private fun userRuns(item: ConversationItem.User, commands: List<CommandChoice>): List<SessionFindRun> {
    val command = userCommandChip(item, commands)
    val runs = mutableListOf<SessionFindRun>()
    item.attachments
        .filterNot { it is PromptPart.Image }
        .forEachIndexed { index, attachment ->
            val name = attachment.promptName().orEmpty()
            if (name.isNotBlank()) {
                runs.add(SessionFindRun(sessionFindIndexedRun(SESSION_FIND_USER_ATTACHMENT_RUN, index), name))
            }
        }
    item.fileReferences.forEachIndexed { index, reference ->
        if (reference.fileName.isNotBlank()) {
            runs.add(SessionFindRun(sessionFindIndexedRun(SESSION_FIND_USER_FILE_RUN, index), reference.fileName))
        }
    }
    command?.let { runs.add(SessionFindRun(SESSION_FIND_USER_COMMAND_RUN, it.name)) }
    val body = command?.body ?: item.displayText
    if (body.isNotBlank()) runs.add(SessionFindRun(SESSION_FIND_USER_BODY_RUN, body))
    return runs
}

private fun systemRuns(item: ConversationItem.System): List<SessionFindRun> {
    if (item.compactionDivider) {
        return listOf(SessionFindRun(SESSION_FIND_SYSTEM_TITLE_RUN, COMPACTION_DIVIDER_LABEL))
    }
    // The credit banner lives above the composer, outside the conversation find scope.
    if (isCreditExhaustedItem(item)) return emptyList()
    if (item.internalOnly || (item.turnBoundary && !item.compactionDivider)) return emptyList()
    return listOfNotNull(
        item.title.takeIf { it.isNotBlank() }?.let { SessionFindRun(SESSION_FIND_SYSTEM_TITLE_RUN, it) },
        item.text.takeIf { it.isNotBlank() }?.let { SessionFindRun(SESSION_FIND_SYSTEM_TEXT_RUN, it) },
    )
}

/**
 * The coordinated subagent block only paints its header while collapsed; the
 * per-subagent titles appear once the block is expanded.
 */
private fun subagentBlockRuns(group: MessageGroup, expandedTools: Map<String, Boolean>): List<SessionFindRun> {
    if (expandedTools["subagents:${group.parent.id}"] != true) return emptyList()
    val members = listOf(group.parent) +
        group.children.filter { it.toolCall() is ConversationItem.Assistant.ToolItem.Subagent }
    return members.mapIndexed { index, member ->
        SessionFindRun(sessionFindIndexedRun(SESSION_FIND_SUBAGENT_RUN, index), subagentCardTitle(member))
    }
}

/** Header detail plus, while expanded, the body a tool card paints. */
private fun toolRuns(item: ToolItem, expanded: Boolean): List<SessionFindRun> {
    // Both chat-session rows build their own text without the find layer, so a
    // hit there would be counted but never painted.
    if (AcpToolInputParser.chatSessionRef(item.rawInput(), item.rawOutput()) != null) return emptyList()
    // The list row only shows a localized status word.
    if (isListChatSessionsTool(item)) return emptyList()
    val runs = mutableListOf<SessionFindRun>()
    // The header paints this detail, so the scanner must search the same text.
    val headerDetail = item.toolCallPresentation().detail
    when (item.name()?.lowercase()) {
        "read" -> ReadToolModel(item).let { model ->
            runs.addSingleFileRuns(headerDetail, model.failureSummary)
        }

        "edit", "write" -> EditToolModel(item).let { model ->
            runs.addSingleFileRuns(headerDetail, model.failureSummary)
            if (expanded) runs.addChangeRows(model)
        }

        "apply_patch", "patch" -> EditToolModel(item).let { model ->
            runs.addDetail(headerDetail)
            if (expanded) runs.addChangeRows(model)
        }

        "bash", "shell", "pwsh", "powershell", "cmd" -> BashToolModel(item).let { model ->
            // Expanded cards paint the command as "$ command"; collapsed headers
            // paint the bare command. Keep the scan text identical to the paint.
            runs.addDetail(if (expanded) headerDetail?.let { "$ $it" } else headerDetail)
            if (expanded) runs.addBody(model.output)
        }

        "grep" -> GrepToolModel(item).let { model ->
            runs.addDetail(headerDetail)
            if (expanded) runs.addBody(model.hit)
        }

        "glob" -> GlobToolModel(item).let { model ->
            runs.addDetail(headerDetail)
            if (expanded) {
                if (model.paths.isEmpty()) {
                    runs.addBody(model.text)
                } else {
                    model.paths.forEachIndexed { index, path ->
                        runs.add(
                            SessionFindRun(
                                sessionFindIndexedRun(SESSION_FIND_TOOL_FILE_RUN, index),
                                FileTreeParser.normalizePath(path),
                            ),
                        )
                    }
                }
            }
        }

        "task" -> SubagentToolModel(item).let { model ->
            runs.addDetail(headerDetail)
            if (expanded) model.body?.let { runs.addBody(it) }
        }

        "webfetch" -> WebFetchToolModel(item).let { model ->
            runs.addDetail(headerDetail)
            if (expanded) runs.addBody(model.text)
        }

        "switch_cwd" -> SwitchCwdToolModel(item).let { model ->
            runs.addDetail(headerDetail)
            if (expanded) runs.addBody(model.text)
        }

        else -> GenericToolModel(item, item.name()).let { model ->
            runs.addDetail(headerDetail)
            if (expanded) runs.addBody(model.output)
        }
    }
    return runs
}

private fun MutableList<SessionFindRun>.addDetail(detail: String?) {
    detail?.takeIf { it.isNotBlank() }?.let { add(SessionFindRun(SESSION_FIND_TOOL_DETAIL_RUN, it)) }
}

private fun MutableList<SessionFindRun>.addBody(body: String?) {
    body?.takeIf { it.isNotBlank() }?.let { add(SessionFindRun(SESSION_FIND_TOOL_BODY_RUN, it)) }
}

/** Every row the expanded edit card paints, in painter order. */
private fun MutableList<SessionFindRun>.addChangeRows(model: EditToolModel) {
    model.rows.forEachIndexed { index, row ->
        add(SessionFindRun(sessionFindIndexedRun(SESSION_FIND_TOOL_ROW_RUN, index), row.path))
    }
}

/** The single-file card paints the file name and the failure summary, nothing else. */
private fun MutableList<SessionFindRun>.addSingleFileRuns(path: String?, failureSummary: String?) {
    path?.let(FileTreeParser::getFileName)?.takeIf { it.isNotBlank() }?.let {
        add(SessionFindRun(SESSION_FIND_TOOL_FILE_RUN, it))
    }
    failureSummary?.takeIf { it.isNotBlank() }?.let {
        add(SessionFindRun(SESSION_FIND_TOOL_FAILURE_RUN, it))
    }
}

/**
 * Markdown a reply paints through the block renderer. It parses and walks the
 * same blocks as the painter, so every hit key matches the run on screen.
 */
private fun markdownRuns(
    text: String,
    streaming: Boolean,
    itemId: String,
    expandedDetails: Map<String, Boolean>,
): List<SessionFindRun> {
    if (text.isBlank()) return emptyList()
    return MarkdownRunOrdinals(
        parseMarkdownDocumentBlocks(text, streaming),
        itemId,
    ) { key, default ->
        expandedDetails[key] ?: default
    }.runs
}
