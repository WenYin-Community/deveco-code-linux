package org.deveco.code.session.replay

/**
 * Groups consecutive user parts that arrive without an ACP messageId into one
 * prompt row. Identified user messages, internal-only notifications, and any
 * non-text or assistant/tool output end the run.
 */
internal class AnonymousUserReplay {
    var userId: String? = null
        private set

    fun endRun(messageId: String?, internalOnly: Boolean, isText: Boolean) {
        if (messageId != null || internalOnly || !isText) userId = null
    }

    /** Row to append the next anonymous text part to, or null for a new row. */
    fun extendTarget(messageId: String?, internalOnly: Boolean): String? =
        userId.takeIf { messageId == null && !internalOnly }

    fun started(userId: String) {
        this.userId = userId
    }

    fun reset() {
        userId = null
    }
}
