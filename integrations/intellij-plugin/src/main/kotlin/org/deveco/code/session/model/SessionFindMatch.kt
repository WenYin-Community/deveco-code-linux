package org.deveco.code.session.model

import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.IndexedMessageGroup
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.ui.AgentProcessSection
import org.deveco.code.session.ui.activityBatchKey
import org.deveco.code.session.ui.agentProcessSections
import org.deveco.code.session.ui.findHighlightRanges
import org.deveco.code.session.ui.messages.FileTreeParser
import org.deveco.code.session.ui.messages.MarkdownBlock
import org.deveco.code.session.ui.messages.parseMarkdownBlocks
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
import org.deveco.code.session.ui.messages.unwrapMarkdownDocumentFence
import org.deveco.code.session.ui.messages.userCommandChip
import org.deveco.code.session.ui.sessionFindMarkdownLinkText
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
)

internal const val SESSION_FIND_USER_BODY_RUN = "user.body"
internal const val SESSION_FIND_SYSTEM_TITLE_RUN = "system.title"
internal const val SESSION_FIND_SYSTEM_TEXT_RUN = "system.text"
internal const val SESSION_FIND_TOOL_DETAIL_RUN = "tool.detail"
internal const val SESSION_FIND_TOOL_FAILURE_RUN = "tool.failure"
internal const val SESSION_FIND_TOOL_BODY_RUN = "tool.body"
internal const val SESSION_FIND_TOOL_FILE_RUN = "tool.file"
internal const val SESSION_FIND_TOOL_ROW_RUN = "tool.row"
internal const val SESSION_FIND_SUBAGENT_RUN = "subagent"
internal const val SESSION_FIND_THOUGHT_RUN = "thought"
internal const val SESSION_FIND_CHILD_TEXT_RUN = "child.text"
internal const val SESSION_FIND_CHILD_PATH_RUN = "child.path"

/** A markdown paragraph has no id, so a hit is addressed by the text that paragraph paints. */
internal const val SESSION_FIND_MARKDOWN_KEY_PREFIX = "md:"

internal fun sessionFindIndexedRun(prefix: String, index: Int): String = "$prefix.$index"

/** The run key of a markdown paragraph: whitespace paints no glyph, so it cannot tell two runs apart. */
internal fun sessionFindRunKeyForMarkdown(text: String): String =
    SESSION_FIND_MARKDOWN_KEY_PREFIX + text.filterNot(Char::isWhitespace)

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
): List<SessionFindMatch> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    val matches = mutableListOf<SessionFindMatch>()
    rows.forEach { row ->
        visibleFindGroups(
            row,
            expandedTools,
            defaultExpandedProcesses,
            inheritedActivityExpansion,
        ).forEach { indexed ->
            // Two runs with the same text cannot be told apart by a painter, so the
            // second one gets a key no painter can claim instead of sharing a key.
            val usedKeys = mutableSetOf<String>()
            displayedRuns(indexed.group, expandedThoughts, expandedTools, commands).forEach { run ->
                val key = if (run.key in usedKeys) run.key + "#" + usedKeys.size else run.key
                usedKeys.add(key)
                findHighlightRanges(run.text, needle).forEachIndexed { ordinal, _ ->
                    if (matches.size >= MAX_SESSION_FIND_HITS) return matches
                    matches.add(SessionFindMatch(indexed.index, indexed.group.parent.id, key, ordinal))
                }
            }
        }
    }
    return matches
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
): List<SessionFindRun> = when (val parent = group.parent) {
    is ConversationItem.User ->
        if (parent.internalOnly) {
            emptyList()
        } else {
            listOf(SessionFindRun(SESSION_FIND_USER_BODY_RUN, userBodyText(parent, commands)))
        }

    // A blank reply never renders a row, so it can never match.
    is ConversationItem.Assistant.Text ->
        if (parent.text.isBlank()) emptyList() else markdownRuns(parent.text)

    // Consecutive reasoning items render as one body under the parent's header.
    is ConversationItem.Assistant.Thought ->
        if (expandedThoughts[parent.id] == true) {
            val text = group.displayText ?: parent.text
            if (text.isBlank()) emptyList() else listOf(SessionFindRun(SESSION_FIND_THOUGHT_RUN, text))
        } else {
            emptyList()
        }

    is ConversationItem.Assistant.ToolItem ->
        if (parent is ConversationItem.Assistant.ToolItem.Subagent) {
            subagentBlockRuns(group, expandedTools)
        } else {
            toolRuns(parent, expandedTools[parent.id] == true)
        }

    is ConversationItem.System -> systemRuns(parent)
}

/** The bubble body: a leading slash command renders as a chip, not as text. */
private fun userBodyText(item: ConversationItem.User, commands: List<CommandChoice>): String =
    userCommandChip(item, commands)?.body ?: item.displayText

private fun systemRuns(item: ConversationItem.System): List<SessionFindRun> {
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
    when (item.name()?.lowercase()) {
        "read" -> ReadToolModel(item).let { model ->
            runs.addSingleFileRuns(model.location?.path, model.failureSummary)
        }

        "edit", "write" -> EditToolModel(item).let { model ->
            runs.addSingleFileRuns(model.location?.path, model.failureSummary)
        }

        "apply_patch", "patch" -> EditToolModel(item).let { model ->
            model.path.takeIf { model.rows.size <= 1 }?.takeIf { it.isNotBlank() }?.let {
                runs.add(SessionFindRun(SESSION_FIND_TOOL_DETAIL_RUN, it))
            }
            if (expanded) {
                model.rows.forEachIndexed { index, row ->
                    runs.add(SessionFindRun(sessionFindIndexedRun(SESSION_FIND_TOOL_ROW_RUN, index), row.path))
                }
            }
        }

        "bash", "shell", "pwsh", "powershell", "cmd" -> BashToolModel(item).let { model ->
            runs.addDetail(model.command)
            if (expanded) runs.addBody(model.output)
        }

        "grep" -> GrepToolModel(item).let { model ->
            runs.addDetail(model.pattern)
            if (expanded) runs.addAll(markdownRuns(model.hit))
        }

        "glob" -> GlobToolModel(item).let { model ->
            runs.addDetail(model.pattern)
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
            runs.addDetail(model.description)
            if (expanded) model.body?.let { runs.addAll(markdownRuns(it)) }
        }

        "webfetch" -> WebFetchToolModel(item).let { model ->
            runs.addDetail(model.url)
            if (expanded) runs.addBody(model.text)
        }

        "switch_cwd" -> SwitchCwdToolModel(item).let { model ->
            runs.addDetail(model.target)
            if (expanded) runs.addBody(model.text)
        }

        else -> GenericToolModel(item, item.name()).let { model ->
            runs.addDetail(model.name)
            if (expanded) runs.addAll(markdownRuns(model.output))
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
 * Markdown a card renders through the block renderer, one run per block it paints.
 * Fenced code is dropped: it is painted by the code highlighter, which carries no
 * find highlight, so a hit there would be counted but never shown.
 */
private fun markdownRuns(text: String): List<SessionFindRun> {
    if (text.isBlank()) return emptyList()
    val blocks = if (text.contains("```")) {
        parseMarkdownBlocks(unwrapMarkdownDocumentFence(text))
            .filter { it.type == MarkdownBlock.Type.TEXT }
            .map { it.content }
    } else {
        listOf(text)
    }
    return blocks.flatMap { block ->
        sessionFindMarkdownChunks(block).map { chunk ->
            SessionFindRun(sessionFindRunKeyForMarkdown(chunk), chunk)
        }
    }
}

/** A line that starts a block of its own, so it never joins the chunk above it. */
private val SESSION_FIND_BLOCK_START =
    Regex("""^\s{0,3}(?:[-+*][ \t]|\d{1,9}[.)][ \t]|#{1,6}[ \t]|>[ \t]?|\||`{3,}|~{3,}|_{3,}|-{3,}|\*{3,})""")
private val SESSION_FIND_BLOCK_MARKER =
    Regex("""^\s{0,3}(?:[-+*][ \t]+|\d{1,9}[.)][ \t]+|#{1,6}[ \t]+|>[ \t]?)""")
private val SESSION_FIND_TABLE_DELIMITER = Regex("""^\s*\|?[\s:|-]*-{3,}[\s:|-]*\|?\s*$""")
private val SESSION_FIND_HTML_TAG = Regex("""</?[A-Za-z][^>]*>""")
private val SESSION_FIND_IMAGE = Regex("""!\[([^\]]*)]\([^)]*\)""")
private val SESSION_FIND_LINK = Regex("""\[([^\]]*)]\(([^)]*)\)""")
private val SESSION_FIND_INLINE_CODE = Regex("""(`+)(.+?)\1""")
private val SESSION_FIND_STRONG = Regex("""(\*\*|__)(.+?)\1""")
private val SESSION_FIND_STRIKETHROUGH = Regex("""~~(.+?)~~""")
private val SESSION_FIND_EMPHASIS = Regex("""(\*|_)(.+?)\1""")

/**
 * The plain text of every block the renderer paints, in document order. The
 * painter derives its own run key from the same text, so a hit is counted and
 * emphasized on the glyphs that are actually on screen.
 */
internal fun sessionFindMarkdownChunks(markdown: String): List<String> {
    if (markdown.isBlank()) return emptyList()
    val chunks = mutableListOf<String>()
    val current = StringBuilder()
    fun flush() {
        if (current.isNotBlank()) chunks.add(sessionFindPlainText(current.toString()))
        current.setLength(0)
    }
    markdown.split('\n').forEach { line ->
        if (line.isBlank()) {
            flush()
            return@forEach
        }
        if (SESSION_FIND_TABLE_DELIMITER.matches(line)) {
            flush()
            return@forEach
        }
        // A table paints one paragraph per cell, so a row cannot be one chunk.
        if (line.trimStart().startsWith("|")) {
            flush()
            line.split('|')
                .map(String::trim)
                .filter { it.isNotBlank() }
                .forEach { cell ->
                    val text = sessionFindPlainText(cell)
                    if (text.isNotBlank()) chunks.add(text)
                }
            return@forEach
        }
        if (current.isNotEmpty() && SESSION_FIND_BLOCK_START.containsMatchIn(line)) flush()
        if (current.isNotEmpty()) current.append('\n')
        current.append(SESSION_FIND_BLOCK_MARKER.replace(line, ""))
    }
    flush()
    return chunks.filter { it.isNotBlank() }
}

/** Inline markers are syntax, not painted text, so a hit inside them is not a hit on screen. */
private fun sessionFindPlainText(text: String): String = text
    .replace(SESSION_FIND_HTML_TAG, "")
    .replace(SESSION_FIND_IMAGE) { it.groupValues[1] }
    .replace(SESSION_FIND_LINK) { sessionFindMarkdownLinkText(it.groupValues[1], it.groupValues[2]) }
    .replace(SESSION_FIND_INLINE_CODE) { it.groupValues[2] }
    .replace(SESSION_FIND_STRONG) { it.groupValues[2] }
    .replace(SESSION_FIND_STRIKETHROUGH) { it.groupValues[1] }
    .replace(SESSION_FIND_EMPHASIS) { it.groupValues[2] }
