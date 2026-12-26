package org.deveco.code.session.ui.selection

import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.IndexedMessageGroup
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.promptName
import org.deveco.code.session.ui.AgentProcessSection
import org.deveco.code.session.ui.activityBatchKey
import org.deveco.code.session.ui.activitySlotPlacement
import org.deveco.code.session.ui.agentProcessSections
import org.deveco.code.session.ui.markdown.MarkdownBlockNode
import org.deveco.code.session.ui.markdown.MarkdownInlineNode
import org.deveco.code.session.ui.markdown.MarkdownSelectionKeys
import org.deveco.code.session.ui.markdown.projectMarkdownBlocks
import org.deveco.code.session.ui.messages.parseMarkdownDocumentBlocks
import org.deveco.code.session.ui.messages.userCommandChip
import org.deveco.code.session.ui.processHasVisibleActivity
internal fun buildSelectionDocument(
    rows: List<ConversationRow>,
    options: SelectionBuildOptions = SelectionBuildOptions(),
    cache: SelectionDocumentCache? = null,
    parse: (text: String, streaming: Boolean) -> List<MarkdownBlockNode> = ::parseMarkdownDocumentBlocks,
): SelectionDocument = SelectionDocument(SelectionDocumentBuilder(rows, options, cache, parse).build())
private class SelectionDocumentBuilder(
    private val rows: List<ConversationRow>,
    options: SelectionBuildOptions,
    private val cache: SelectionDocumentCache?,
    private val parse: (String, Boolean) -> List<MarkdownBlockNode>,
) {
    // Swapped per cached message/card so the cache recorder can capture option lookups.
    private var options = options
    private val blocks = mutableListOf<SelectionBlock>()
    private val seenAssistantIds = mutableSetOf<String>()
    private val seenCardOwners = mutableSetOf<String>()
    fun build(): List<SelectionBlock> {
        rows.forEach { row ->
            when (row) {
                is ConversationRow.Item -> row.groups.forEach { indexed ->
                    addGroupWithDecorations(indexed)
                    addTurnFooter(indexed.group.parent.id)
                }

                is ConversationRow.Activity -> {
                    val placement = activitySlotPlacement(row.groups, options.expandedTools[row.id] == true)
                    placement.inline.forEach(::addGroupWithDecorations)
                    placement.afterFold.forEach(::addGroupDecorations)
                }

                is ConversationRow.Process -> addProcessRow(row)
            }
        }
        cache?.retain(seenAssistantIds)
        cache?.retainCards(seenCardOwners)
        return blocks.toList()
    }

    private fun addPromotedCard(ownerId: String, token: Any?, state: Any?, item: ConversationItem) {
        addCard(ownerId, token, state) { projectSingleCard(item, options, options.cardInputs) }
    }

    private fun addGroup(indexed: IndexedMessageGroup) {
        val group = indexed.group
        when (val parent = group.parent) {
            is ConversationItem.User -> if (isVisibleUser(parent)) addUser(parent)

            is ConversationItem.Assistant.Text ->
                if (parent.text.isNotBlank()) addAssistant(parent) else addPromotedChildren(group)

            else -> addCard(parent.id, cardToken(parent, group), cardState(parent, group)) {
                projectGroupCards(group, options, options.cardInputs)
            }
        }
    }

    private fun addPromotedChildren(group: MessageGroup) {
        group.children.forEach { child ->
            when (child) {
                is ConversationItem.User -> if (isVisibleUser(child)) addUser(child)
                is ConversationItem.Assistant.Text -> if (child.text.isNotBlank()) addAssistant(child)
                is ConversationItem.Assistant.Thought -> addPromotedCard(child.id, child.text, child.state, child)
                is ToolItem -> addPromotedCard(child.id, child.native, null, child)
                is ConversationItem.System -> addPromotedCard(child.id, child, null, child)
            }
        }
    }

    private fun addGroupWithDecorations(indexed: IndexedMessageGroup) {
        addGroup(indexed)
        addGroupDecorations(indexed)
    }

    private fun addProcessRow(row: ConversationRow.Process) {
        val processKey = row.activityRowId ?: row.id
        val expanded = options.expandedTools[processKey] ?: (processKey in options.defaultExpandedProcesses)
        val activityExpanded = expanded && processHasVisibleActivity(row.activityGroups)
        if (activityExpanded) {
            agentProcessSections(row.activityGroups).forEach { section ->
                when (section) {
                    is AgentProcessSection.Group -> addGroupWithDecorations(section.group)

                    is AgentProcessSection.Batch -> {
                        val batchExpanded = options.expandedTools[activityBatchKey(section.groups)] == true
                        val placement = activitySlotPlacement(section.groups, batchExpanded)
                        placement.inline.forEach(::addGroupWithDecorations)
                        placement.afterFold.forEach(::addGroupDecorations)
                    }
                }
            }
        }
        activitySlotPlacement(row.activityGroups, activityExpanded).afterFold.forEach(::addGroupDecorations)
        row.finalBodies.forEach(::addGroupWithDecorations)
        // turnFooters holds exactly the anchors processFooterAnchor picks, mirroring the renderer's footerGroup.
        firstFooterAnchor(row.groups) { it in options.cardInputs.turnFooters }?.group?.parent?.id?.let(::addTurnFooter)
    }

    private fun addGroupDecorations(indexed: IndexedMessageGroup) {
        val anchorId = indexed.group.parent.id
        groupDecorationSlots(indexed, options.cardInputs).forEach { slot ->
            when (slot) {
                is SelectionDecorationSlot.Banners -> addCard("banners:$anchorId", slot.items, null) {
                    completionBannerBlocks(slot.items, options.cardInputs.texts.subagentTitleOf)
                }

                is SelectionDecorationSlot.Summary -> addCard("summary:$anchorId", slot.members, null) {
                    val countTextOf = options.cardInputs.texts.summaryCountTextOf
                    listOfNotNull(turnSummaryBlock(slot.anchorId, slot.members.size, countTextOf))
                }
            }
        }
    }

    private fun addTurnFooter(anchorId: String) {
        val input = options.cardInputs.turnFooters[anchorId] ?: return
        addCard("footer:$anchorId", input, null) {
            val inputs = options.cardInputs
            val titleOf = inputs.texts.changeCardTitleOf
            turnFooterBlocks(anchorId, input, inputs.turnChangesExpanded, titleOf, options.renderedText)
        }
    }

    private fun addCard(ownerId: String, token: Any?, state: Any?, project: () -> List<SelectionBlock>) {
        seenCardOwners += ownerId
        val cached = cache?.reuseCard(ownerId, token, state, options)
        if (cached != null) {
            blocks += cached
            return
        }
        projectRecorded(
            cache?.let { SelectionDocumentCache.CardRecorder(options) },
            { it.options },
            { blocks += project() },
        ) { recorder, recorded ->
            cache?.storeCard(ownerId, token, state, recorder, recorded)
        }
    }

    private fun <T : Any> projectRecorded(
        recorder: T?,
        recorderOptions: (T) -> SelectionBuildOptions,
        project: () -> Unit,
        store: (T, List<SelectionBlock>) -> Unit,
    ) {
        if (recorder == null) {
            project()
            return
        }
        val outerOptions = options
        options = recorderOptions(recorder)
        val start = blocks.size
        project()
        options = outerOptions
        store(recorder, blocks.subList(start, blocks.size).toList())
    }

    private fun cardToken(parent: ConversationItem, group: MessageGroup): Any? = when (parent) {
        // Standalone thought must tokenize on live text; displayText is rebuilt per rows.
        is ConversationItem.Assistant.Thought ->
            if (group.children.isEmpty()) parent.text else group.displayText ?: parent.text

        // Cache key by reference identity: native updates must replace copy-on-write, never mutate in place.
        is ToolItem -> parent.native

        else -> parent
    }

    // Child content is read in place by the projection, so it joins the reuse contract.
    private fun cardState(parent: ConversationItem, group: MessageGroup): Any? = when (parent) {
        is ConversationItem.Assistant.Thought -> parent.state

        is ToolItem -> group.children.map { child ->
            when (child) {
                is ConversationItem.Assistant.Thought -> child.text
                is ToolItem -> child.native
                else -> child
            }
        }

        else -> null
    }

    private fun isVisibleUser(item: ConversationItem.User): Boolean =
        !item.internalOnly || userCommandChip(item, options.commands)
            ?.let { command -> options.subtaskCommandNames.any { it.equals(command.name, ignoreCase = true) } } == true

    private fun addUser(item: ConversationItem.User) {
        val command = userCommandChip(item, options.commands)
        val chipsGroup = "${item.id}:chips"
        var chipEmitted = false

        fun addChip(blockKey: String, text: String) {
            val join = if (chipEmitted) SelectionJoin.INLINE else SelectionJoin.BLOCK
            blocks += SelectionBlock.atom(blockKey, item.id, text, join, chipsGroup)
            chipEmitted = true
        }

        val attachments = item.attachments
        attachments.forEachIndexed { index, part ->
            if (part is PromptPart.Image) {
                val blockKey = userAttachKey(item.id, index)
                val alt = listOf(MarkdownInlineNode.Text(part.name))
                val image = MarkdownInlineNode.Image(source = part.path.orEmpty(), title = null, alt = alt)
                addChip(blockKey, options.imageText(blockKey, image))
            }
        }
        attachments.forEachIndexed { index, part ->
            if (part !is PromptPart.Image) addChip(userAttachKey(item.id, index), part.promptName().orEmpty())
        }
        item.fileReferences.forEachIndexed { index, reference ->
            val label = if (reference.hasLineRange) {
                "${reference.fileName} ${reference.lineRange}"
            } else {
                reference.fileName
            }
            addChip(userFileKey(item.id, index), label)
        }
        if (command != null) addChip(userCommandKey(item.id), command.name)
        val bodyText = command?.body ?: item.displayText
        if (bodyText.isNotBlank()) {
            val join = if (chipEmitted) SelectionJoin.NEWLINE else SelectionJoin.BLOCK
            blocks += SelectionBlock.text(userBodyKey(item.id), item.id, bodyText, join)
        }
    }

    private fun addAssistant(item: ConversationItem.Assistant.Text) {
        seenAssistantIds += item.id
        val streaming = item.state is AssistantContentState.Streaming
        val cached = cache?.reuse(item.id, item.text, streaming, options)
        if (cached != null) {
            blocks += cached
            return
        }
        projectRecorded(
            cache?.let { SelectionDocumentCache.Recorder(options) },
            { it.options },
            {
                val parsed = parse(item.text, streaming)
                if (parsed.isNotEmpty()) {
                    val keys = MarkdownSelectionKeys(parsed, item.id, detailsScope = item.id)
                    blocks += projectMarkdownBlocks(parsed, item.id, keys, options)
                }
            },
        ) { recorder, recorded ->
            cache?.store(item.id, item.text, streaming, recorder, recorded)
        }
    }
}

/** Stores option lookups made during projection and re-checks only those recorded keys. */
internal class RecordedLookup<K, V> {
    private val values = mutableMapOf<K, V>()

    fun record(key: K, value: V) {
        values[key] = value
    }

    fun matches(check: (K, V) -> Boolean): Boolean = values.all { (key, value) -> check(key, value) }
}

/** Reuses entries only on identical text/token, equal state/streaming, and matching recorded option lookups. */
internal class SelectionDocumentCache {
    internal class ImageInput(val image: MarkdownInlineNode.Image, val text: String)
    internal class BlockMathInput(val content: String, val failed: Boolean)

    private class Entry(
        val text: String,
        val streaming: Boolean,
        val details: RecordedLookup<String, Boolean?>,
        val images: RecordedLookup<String, ImageInput>,
        val blockMath: RecordedLookup<String, BlockMathInput>,
        val inlineMath: RecordedLookup<String, Boolean>,
        val blocks: List<SelectionBlock>,
    )

    private val entries = mutableMapOf<String, Entry>()

    fun reuse(
        messageId: String,
        text: String,
        streaming: Boolean,
        options: SelectionBuildOptions,
    ): List<SelectionBlock>? {
        val entry = entries[messageId] ?: return null
        if (entry.text !== text || entry.streaming != streaming) return null
        if (!entry.details.matches { key, value -> options.detailsExpanded[key] == value }) return null
        if (!entry.images.matches { k, i -> options.imageText(k, i.image) == i.text }) return null
        if (!entry.blockMath.matches { k, i -> options.blockMathFailed(k, i.content) == i.failed }) return null
        if (!entry.inlineMath.matches { c, f -> options.inlineMathFailed(c) == f }) return null
        return entry.blocks
    }

    fun store(messageId: String, text: String, streaming: Boolean, recorder: Recorder, blocks: List<SelectionBlock>) {
        entries[messageId] = Entry(
            text,
            streaming,
            recorder.details,
            recorder.images,
            recorder.blockMath,
            recorder.inlineMath,
            blocks,
        )
    }

    fun retain(messageIds: Set<String>) {
        entries.keys.retainAll(messageIds)
    }

    private class CardEntry(
        val token: Any?,
        val state: Any?,
        val expandedThoughts: RecordedLookup<String, Boolean?>,
        val expandedTools: RecordedLookup<String, Boolean?>,
        val turnChangesExpanded: RecordedLookup<String, Boolean?>,
        val subagentTitles: RecordedLookup<ConversationItem, String>,
        val summaryCounts: RecordedLookup<Int, String>,
        val changeCardTitles: RecordedLookup<Int, String>,
        val chatSessionActions: RecordedLookup<Pair<Boolean, Boolean>, String>,
        val chatSessionStatuses: RecordedLookup<String?, String?>,
        val renderedTexts: RecordedLookup<String, String?>,
        val blocks: List<SelectionBlock>,
    )

    private val cardEntries = mutableMapOf<String, CardEntry>()

    fun reuseCard(ownerId: String, token: Any?, state: Any?, options: SelectionBuildOptions): List<SelectionBlock>? {
        val entry = cardEntries[ownerId] ?: return null
        if (entry.token !== token || entry.state != state) return null
        if (!entry.expandedThoughts.matches { k, v -> options.expandedThoughts[k] == v }) return null
        if (!entry.expandedTools.matches { k, v -> options.expandedTools[k] == v }) return null
        val inputs = options.cardInputs
        val texts = inputs.texts
        if (!entry.turnChangesExpanded.matches { k, v -> inputs.turnChangesExpanded[k] == v }) return null
        if (!entry.subagentTitles.matches { item, title -> texts.subagentTitleOf(item) == title }) return null
        if (!entry.summaryCounts.matches { count, text -> texts.summaryCountTextOf(count) == text }) return null
        if (!entry.changeCardTitles.matches { n, t -> texts.changeCardTitleOf(n) == t }) return null
        if (!entry.chatSessionActions.matches { a, t -> texts.chatSessionActionOf(a.first, a.second) == t }) return null
        if (!entry.chatSessionStatuses.matches { s, t -> texts.chatSessionStatusOf(s) == t }) return null
        if (!entry.renderedTexts.matches { blockKey, text -> options.renderedText(blockKey) == text }) return null
        return entry.blocks
    }

    fun storeCard(ownerId: String, token: Any?, state: Any?, recorder: CardRecorder, blocks: List<SelectionBlock>) {
        cardEntries[ownerId] = CardEntry(
            token, state, recorder.expandedThoughts, recorder.expandedTools, recorder.turnChangesExpanded,
            recorder.subagentTitles, recorder.summaryCounts, recorder.changeCardTitles,
            recorder.chatSessionActions, recorder.chatSessionStatuses, recorder.renderedTexts, blocks,
        )
    }

    fun retainCards(ownerIds: Set<String>) {
        cardEntries.keys.retainAll(ownerIds)
    }

    /** Wraps build options to record every lookup that affects one assistant message's blocks. */
    class Recorder(sourceOptions: SelectionBuildOptions) {
        val details = RecordedLookup<String, Boolean?>()
        val images = RecordedLookup<String, ImageInput>()
        val blockMath = RecordedLookup<String, BlockMathInput>()
        val inlineMath = RecordedLookup<String, Boolean>()

        val options: SelectionBuildOptions = sourceOptions.copy(
            detailsExpanded = RecordingBooleanMap(sourceOptions.detailsExpanded, details::record),
            imageText = { blockKey, image ->
                sourceOptions.imageText(blockKey, image).also { images.record(blockKey, ImageInput(image, it)) }
            },
            blockMathFailed = { blockKey, content ->
                sourceOptions.blockMathFailed(blockKey, content).also {
                    blockMath.record(blockKey, BlockMathInput(content, it))
                }
            },
            inlineMathFailed = { content ->
                sourceOptions.inlineMathFailed(content).also { inlineMath.record(content, it) }
            },
        )
    }

    /** Wraps build options to record every lookup that affects one card owner's blocks. */
    class CardRecorder(sourceOptions: SelectionBuildOptions) {
        val expandedThoughts = RecordedLookup<String, Boolean?>()
        val expandedTools = RecordedLookup<String, Boolean?>()
        val turnChangesExpanded = RecordedLookup<String, Boolean?>()
        val subagentTitles = RecordedLookup<ConversationItem, String>()
        val summaryCounts = RecordedLookup<Int, String>()
        val changeCardTitles = RecordedLookup<Int, String>()
        val chatSessionActions = RecordedLookup<Pair<Boolean, Boolean>, String>()
        val chatSessionStatuses = RecordedLookup<String?, String?>()
        val renderedTexts = RecordedLookup<String, String?>()

        private val inputs = sourceOptions.cardInputs
        private val sourceTexts = inputs.texts

        val options: SelectionBuildOptions = sourceOptions.copy(
            expandedThoughts = RecordingBooleanMap(sourceOptions.expandedThoughts, expandedThoughts::record),
            expandedTools = RecordingBooleanMap(sourceOptions.expandedTools, expandedTools::record),
            renderedText = { blockKey ->
                sourceOptions.renderedText(blockKey).also { renderedTexts.record(blockKey, it) }
            },
            cardInputs = inputs.copy(
                turnChangesExpanded = RecordingBooleanMap(inputs.turnChangesExpanded, turnChangesExpanded::record),
                texts = SelectionCardTexts(
                    subagentTitleOf = { item ->
                        sourceTexts.subagentTitleOf(item).also { subagentTitles.record(item, it) }
                    },
                    summaryCountTextOf = { count ->
                        sourceTexts.summaryCountTextOf(count).also { summaryCounts.record(count, it) }
                    },
                    changeCardTitleOf = { count ->
                        sourceTexts.changeCardTitleOf(count).also { changeCardTitles.record(count, it) }
                    },
                    chatSessionActionOf = { running, failed ->
                        sourceTexts.chatSessionActionOf(running, failed).also {
                            chatSessionActions.record(running to failed, it)
                        }
                    },
                    chatSessionStatusOf = { status ->
                        sourceTexts.chatSessionStatusOf(status).also { chatSessionStatuses.record(status, it) }
                    },
                ),
            ),
        )
    }

    private class RecordingBooleanMap(
        private val delegate: Map<String, Boolean>,
        private val onGet: (String, Boolean?) -> Unit,
    ) : Map<String, Boolean> by delegate {
        override fun get(key: String): Boolean? = delegate[key].also { onGet(key, it) }
    }
}
