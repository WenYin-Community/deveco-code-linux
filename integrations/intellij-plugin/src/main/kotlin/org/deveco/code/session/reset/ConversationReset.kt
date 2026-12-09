package org.deveco.code.session.reset

import org.deveco.code.session.model.ChatSession

internal class ConversationReset(
    private val chatSession: ChatSession,
    private val clearConversationThread: () -> Unit,
    private val cancelPermissionRequests: () -> Unit,
    private val cancelElicitationQuestions: () -> Unit,
    private val clearTokenUsage: () -> Unit,
    private val clearEditTracker: () -> Unit,
    private val stopPromptWatchdog: () -> Unit,
    private val resetConversationLoader: () -> Unit,
    private val resetSessionStatus: () -> Unit,
) {
    fun clear() {
        clearConversationThread()
        cancelPermissionRequests()
        cancelElicitationQuestions()
        chatSession.clearDraftState()
        clearTokenUsage()
        clearEditTracker()
        stopPromptWatchdog()
        resetConversationLoader()
        resetSessionStatus()
    }
}
