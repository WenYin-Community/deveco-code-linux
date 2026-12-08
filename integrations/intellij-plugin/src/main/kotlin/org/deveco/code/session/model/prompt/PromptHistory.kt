package org.deveco.code.session.model.prompt

import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread

private const val MAX_SUBMITTED_PROMPTS = 50

/**
 * Composer history derived from committed user prompts. Unlike tool-card-latest we keep
 * internalOnly slash commands here: `/subtask`, `/compact`, and `/debug` hide their bubble
 * live, but their typed prompt must remain recallable. Assistant-only injections are still
 * excluded by [Prompt.hasUserVisibleContent].
 */
internal class PromptHistory(private val conversation: ConversationThread) {
    private var navigationIndex = -1

    val prompts: List<Prompt>
        get() = conversation.items()
            .asSequence()
            .filterIsInstance<ConversationItem.User>()
            .map { it.input.prompt.userVisible }
            .filter { it.hasUserVisibleContent }
            .toList()
            .asReversed()
            .distinctAdjacent()
            .take(MAX_SUBMITTED_PROMPTS)

    /** `direction < 0` walks older; `direction > 0` walks newer. */
    fun navigate(direction: Int): Prompt? {
        val history = prompts
        navigationIndex = nextPromptHistoryIndex(history.size, navigationIndex, direction)
        return history.getOrNull(navigationIndex)
    }

    fun resetNavigation() {
        navigationIndex = -1
    }
}

private fun <T> List<T>.distinctAdjacent(): List<T> = buildList {
    for (item in this@distinctAdjacent) {
        if (lastOrNull() != item) add(item)
    }
}

internal fun nextPromptHistoryIndex(historySize: Int, historyIndex: Int, direction: Int): Int {
    if (historySize == 0) return -1
    return when {
        direction < 0 -> (historyIndex + 1) % historySize
        historyIndex <= 0 -> -1
        else -> historyIndex - 1
    }
}
