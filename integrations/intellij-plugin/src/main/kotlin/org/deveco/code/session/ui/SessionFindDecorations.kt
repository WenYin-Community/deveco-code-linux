package org.deveco.code.session.ui

import org.deveco.code.session.model.SESSION_FIND_ACTIVITY_HEADER_RUN
import org.deveco.code.session.model.SESSION_FIND_SUBAGENT_COMPLETION_RUN
import org.deveco.code.session.model.SESSION_FIND_TURN_CHANGE_ERROR_RUN
import org.deveco.code.session.model.SESSION_FIND_TURN_CHANGE_RUN
import org.deveco.code.session.model.SESSION_FIND_TURN_ERROR_RUN
import org.deveco.code.session.model.SessionFindDecoration
import org.deveco.code.session.model.SessionFindRun
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.IndexedMessageGroup
import org.deveco.code.session.model.conversation.TurnFooterAnchors
import org.deveco.code.session.model.isCreditExhaustedError
import org.deveco.code.session.model.sessionFindIndexedRun
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.ui.messages.subagentCardTitle
import org.deveco.code.session.ui.messages.visibleTurnChanges

/**
 * Find runs painted by row-level decorations instead of a message group:
 * activity/batch headers, completion banners, turn footers and change cards.
 * The scanner and the painters must derive the same points from this data.
 */
internal fun sessionFindDecorations(
    rows: List<ConversationRow>,
    anchors: TurnFooterAnchors,
    anchorItemsById: Map<String, ConversationItem>,
    promptByAnchor: Map<String, ConversationItem.User>,
    promptOrdinalById: Map<String, Int>,
    turnChangesByPromptOrdinal: Map<Int, TurnChangeSnapshot>,
    turnChangesExpanded: Map<String, Boolean>,
    completionBanners: Map<Int, List<ConversationItem>>,
    expandedTools: Map<String, Boolean>,
    defaultExpandedProcesses: Set<String>,
    turnChangeErrorForPrompt: (String?) -> String?,
): List<SessionFindDecoration> = buildList {
    rows.forEach rowLoop@{ row ->
        row.groups.forEach { indexed ->
            completionBanners[indexed.index]?.forEach { banner ->
                add(
                    SessionFindDecoration(
                        groupIndex = indexed.index,
                        itemId = banner.id,
                        runs = listOf(
                            SessionFindRun(
                                SESSION_FIND_SUBAGENT_COMPLETION_RUN,
                                subagentCardTitle(banner),
                            ),
                        ),
                    ),
                )
            }
        }

        when (row) {
            is ConversationRow.Item -> row.groups.forEach { indexed ->
                addFooterDecoration(
                    indexed,
                    anchors,
                    anchorItemsById,
                    promptByAnchor,
                    promptOrdinalById,
                    turnChangesByPromptOrdinal,
                    turnChangesExpanded,
                    turnChangeErrorForPrompt,
                )
            }

            is ConversationRow.Activity -> {
                val first = row.groups.firstOrNull() ?: return@rowLoop
                add(
                    SessionFindDecoration(
                        groupIndex = first.index,
                        itemId = row.id,
                        runs = listOfNotNull(
                            activityBatchHeaderPresentation(row.groups).findRunText()?.let {
                                SessionFindRun(SESSION_FIND_ACTIVITY_HEADER_RUN, it)
                            },
                        ),
                    ),
                )
            }

            is ConversationRow.Process -> {
                val processKey = row.activityRowId ?: row.id
                val expanded = expandedTools[processKey] ?: (processKey in defaultExpandedProcesses)
                if (expanded) {
                    agentProcessSections(row.activityGroups).forEach sectionLoop@{ section ->
                        if (section !is AgentProcessSection.Batch) return@sectionLoop
                        add(
                            SessionFindDecoration(
                                groupIndex = section.groups.first().index,
                                itemId = activityBatchKey(section.groups),
                                runs = listOfNotNull(
                                    activityBatchHeaderPresentation(section.groups).findRunText()?.let {
                                        SessionFindRun(SESSION_FIND_ACTIVITY_HEADER_RUN, it)
                                    },
                                ),
                            ),
                        )
                    }
                }
                row.groups.asReversed().firstOrNull { indexed ->
                    anchors.terminalStatusByAnchorId.containsKey(indexed.group.parent.id) ||
                        (
                            anchors.agentByAnchorId[indexed.group.parent.id]
                                ?.let(anchorItemsById::get) as? ConversationItem.Assistant.Text
                            )?.isComplete == true
                }?.let { indexed ->
                    addFooterDecoration(
                        indexed,
                        anchors,
                        anchorItemsById,
                        promptByAnchor,
                        promptOrdinalById,
                        turnChangesByPromptOrdinal,
                        turnChangesExpanded,
                        turnChangeErrorForPrompt,
                    )
                }
            }
        }
    }
}

private fun MutableList<SessionFindDecoration>.addFooterDecoration(
    indexed: IndexedMessageGroup,
    anchors: TurnFooterAnchors,
    anchorItemsById: Map<String, ConversationItem>,
    promptByAnchor: Map<String, ConversationItem.User>,
    promptOrdinalById: Map<String, Int>,
    turnChangesByPromptOrdinal: Map<Int, TurnChangeSnapshot>,
    turnChangesExpanded: Map<String, Boolean>,
    turnChangeErrorForPrompt: (String?) -> String?,
) {
    val group = indexed.group
    val status = anchors.terminalStatusByAnchorId[group.parent.id]
    val footerAgent = anchors.agentByAnchorId[group.parent.id]
        ?.let(anchorItemsById::get) as? ConversationItem.Assistant.Text
    if (status == null && footerAgent?.isComplete != true) return

    val runs = mutableListOf<SessionFindRun>()
    status?.errorText?.takeIf { it.isNotBlank() }?.let { error ->
        if (!isCreditExhaustedError(error, status.creditExhausted)) {
            runs.add(SessionFindRun(SESSION_FIND_TURN_ERROR_RUN, error))
        }
    }

    val promptItem = promptByAnchor[group.parent.id]
    val snapshot = promptItem?.id
        ?.let(promptOrdinalById::get)
        ?.let(turnChangesByPromptOrdinal::get)
    val changes = snapshot?.changes.orEmpty()
    if (changes.isNotEmpty()) {
        val expanded = promptItem?.id?.let(turnChangesExpanded::get) == true
        visibleTurnChanges(changes, expanded).forEachIndexed { index, change ->
            runs.add(
                SessionFindRun(
                    sessionFindIndexedRun(SESSION_FIND_TURN_CHANGE_RUN, index),
                    // Middle ellipsis always keeps the file name, so it is the
                    // longest path fragment guaranteed to stay on screen.
                    change.name,
                ),
            )
        }
        turnChangeErrorForPrompt(promptItem?.id)
            ?.takeIf { it.isNotBlank() }
            ?.let { error -> runs.add(SessionFindRun(SESSION_FIND_TURN_CHANGE_ERROR_RUN, error)) }
    }

    if (runs.isNotEmpty()) {
        add(SessionFindDecoration(indexed.index, group.parent.id, runs))
    }
}
