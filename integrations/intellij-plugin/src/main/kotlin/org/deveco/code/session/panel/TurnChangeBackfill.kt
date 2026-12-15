package org.deveco.code.session.panel

import org.deveco.code.session.model.conversation.ConversationItem

/**
 * A healthy card map can still be incomplete: a turn finishes while the chat
 * tab is bound to another session, so its ordinal was never captured. Check
 * the completed ordinals before treating the map as fully repaired.
 */
internal fun turnChangeSnapshotsNeedBackfill(persisted: Map<Int, TurnChangeSnapshot>, completedTurns: Int): Boolean {
    if (persisted.isEmpty()) return true
    if ((0 until completedTurns).any { it !in persisted }) return true
    return persisted.values.any { snapshot ->
        snapshot.changes.isEmpty() ||
            snapshot.needsTurnCountRecovery() ||
            snapshot.changes.any { it.hasIdenticalSides() } ||
            snapshot.changes.any { it.normalizedTurnCounts() != it }
    }
}

/**
 * The transcript prefix owned by completed turns. The active prompt's partial
 * tool records must never be persisted as its card.
 */
internal fun completedTurnCards(cards: List<ConversationItem>, turnActive: Boolean): List<ConversationItem> {
    if (!turnActive) return cards
    val activePrompt = cards.indexOfLast { (it as? ConversationItem.User)?.internalOnly == false }
    return if (activePrompt < 0) cards else cards.subList(0, activePrompt)
}
