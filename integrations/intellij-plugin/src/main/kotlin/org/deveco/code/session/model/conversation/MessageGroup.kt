package org.deveco.code.session.model.conversation

/**
 * One rendered conversation row. Only a merged reasoning stream uses [children]
 * and [displayText]; every other conversation item is a standalone group.
 */
internal data class MessageGroup(
    val parent: ConversationItem,
    val children: List<ConversationItem> = emptyList(),
    val displayText: String? = null,
)

/**
 * Groups a flat list of [ConversationItem]s into [MessageGroup]s.
 *
 * Rules:
 * - THOUGHT messages never join AGENT/TOOL groups; consecutive ones merge into a
 *   single group (their text is concatenated).
 * - USER and SYSTEM messages are always standalone groups.
 * - Consecutive subagent tool calls merge into one group.
 * - Other tool calls are standalone groups, regardless of kind or file paths.
 * - AGENT text is always its own group.
 */
internal fun groupMessages(messages: List<ConversationItem>): List<MessageGroup> {
    if (messages.isEmpty()) return emptyList()

    val groups = mutableListOf<MessageGroup>()
    var thoughtBuffer = mutableListOf<ConversationItem>()
    var subagentBuffer = mutableListOf<ConversationItem>()

    fun flushThoughts() {
        if (thoughtBuffer.isEmpty()) return
        // Consecutive THOUGHT items belong to one reasoning stream (older persisted
        // sessions split them). Keep the source nodes untouched and project display text separately.
        val thoughts = thoughtBuffer.toList()
        groups.add(
            MessageGroup(
                parent = thoughts.first(),
                children = thoughts.drop(1),
                displayText = thoughts.joinToString(separator = "") { it.text },
            ),
        )
        thoughtBuffer = mutableListOf()
    }

    fun flushSubagents() {
        if (subagentBuffer.isEmpty()) return
        groups.add(MessageGroup(subagentBuffer.first(), subagentBuffer.drop(1)))
        subagentBuffer = mutableListOf()
    }

    for (item in messages) {
        if (item is ConversationItem.Assistant.Thought) {
            flushSubagents()
            thoughtBuffer.add(item)
            continue
        }
        if (item is ConversationItem.Assistant.ToolItem.Subagent) {
            flushThoughts()
            subagentBuffer.add(item)
            continue
        }
        flushThoughts()
        flushSubagents()
        groups.add(MessageGroup(item))
    }
    flushThoughts()
    flushSubagents()

    return groups
}
