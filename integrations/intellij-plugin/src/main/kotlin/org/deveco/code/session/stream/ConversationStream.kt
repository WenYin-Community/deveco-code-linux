package org.deveco.code.session.stream

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionUpdate
import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.ChatSession
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.replay.ConversationReplay

/** Projects ACP text and thought deltas into the conversation model. */
@OptIn(UnstableApi::class)
internal class ConversationStream(
    private val chatSession: ChatSession,
    private val replay: ConversationReplay,
    private val onDebugModeChanged: (Boolean) -> Unit,
    private val onThoughtExpansionChanged: (id: String, expanded: Boolean) -> Unit,
    private val log: Logger = Logger.getInstance(ConversationStream::class.java),
) {
    @Volatile
    private var activeThoughtId: String? = null

    @Volatile
    var activeAssistantMessageId: String? = null
        private set

    fun onAgentMessage(update: SessionUpdate.AgentMessageChunk) {
        val messageId = update.messageId?.value
        val meta = update._meta as? JsonObject
        val error = meta?.get("error") as? JsonObject
        val debugState = meta?.get("debugState") as? JsonObject
        val text = (update.content as? ContentBlock.Text)?.text
        when {
            debugState != null -> appendDebugStateMarker(debugState, text)

            error != null && !text.isNullOrEmpty() -> {
                val firstTerminalError = !chatSession.conversation.terminalErrorHandled
                val errorType = (error["type"] as? JsonPrimitive)?.contentOrNull
                if (messageId != null && !messageId.startsWith("error-")) {
                    chatSession.conversation.markAgentError(messageId, text, errorType)
                } else {
                    chatSession.conversation.markLastAgentWithError(text, errorType = errorType)
                }
                // Invalidate any snapshot fetched before the live failure, then
                // let the turn-dirty refresh reconcile it against durable state.
                if (firstTerminalError) chatSession.markSnapshotDirty()
            }

            text != null -> appendAgent(messageId ?: "streaming-agent", text)
        }
    }

    fun onThought(update: SessionUpdate.AgentThoughtChunk) {
        val text = (update.content as? ContentBlock.Text)?.text ?: return
        val messageId = update.messageId?.value
        val id = messageId?.let { "thought-$it" } ?: activeThoughtId ?: "thought-${System.nanoTime()}"
        val sourceMessageId = messageId ?: activeAssistantMessageId
        val (thought, created) = chatSession.conversation.appendThoughtChunk(messageId, text)
        if (chatSession.conversation.sourceMessageId(thought.id) == null) {
            chatSession.conversation.bindSourceMessageId(thought.id, sourceMessageId)
        }
        if (created) onThoughtExpansionChanged(thought.id, true)
        activeThoughtId = id
    }

    fun finishThought() {
        chatSession.conversation.finishThought()?.let { thought ->
            thought.setExpanded(false)
            onThoughtExpansionChanged(thought.id, false)
        }
        activeThoughtId = null
    }

    fun resetActiveAssistantMessage() {
        activeAssistantMessageId = null
    }

    fun resetActiveStreamIds() {
        activeThoughtId = null
        activeAssistantMessageId = null
    }

    private fun appendAgent(id: String, chunk: String) {
        activeAssistantMessageId = id
        val userCount = chatSession.conversation.items().count {
            it is ConversationItem.User && !it.internalOnly
        }
        val interrupted = replay.complete &&
            !chatSession.prompting &&
            userCount > 0 &&
            userCount - 1 in replay.interruptedIndices
        if (interrupted) {
            val last = chatSession.conversation.items().lastOrNull() as? ConversationItem.Assistant.Text
            if (last != null && last.text.isEmpty() && last.errorText == null) {
                last.setState(AssistantContentState.Interrupted())
                last.updateCompletedAt(System.currentTimeMillis())
            }
        }
        val appended = chatSession.conversation.appendAgentChunk(
            id = id,
            chunk = chunk,
            replayComplete = replay.complete,
            isPrompting = chatSession.prompting,
            isLoading = chatSession.status.sessionLoading,
        )
        if (!appended && interrupted) {
            (chatSession.conversation.message(id) as? ConversationItem.Assistant.Text)?.apply {
                setState(AssistantContentState.Interrupted())
                updateCompletedAt(System.currentTimeMillis())
            }
        }
        chatSession.conversation.bindSourceMessageId(id, id)
        if (!appended) {
            log.info("Dropped late agent chunk for messageId=$id")
        }
    }

    private fun appendDebugStateMarker(meta: JsonObject, fallbackText: String?) {
        val state = (meta["state"] as? JsonPrimitive)?.contentOrNull
        val condition = (meta["condition"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val command = (meta["command"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        when (state) {
            "set", "status" -> onDebugModeChanged(true)
            "cleared", "none" -> onDebugModeChanged(false)
        }
        val active = state == "set" || state == "status"
        val text = when {
            active && condition.isNotEmpty() -> MyMessageBundle.message("session.debug.state.active", condition)

            active -> MyMessageBundle.message("session.debug.state.active.empty")

            state == "cleared" && condition.isNotEmpty() ->
                MyMessageBundle.message("session.debug.state.cleared", condition)

            state == "cleared" -> MyMessageBundle.message("session.debug.state.cleared.empty")

            state == "none" -> MyMessageBundle.message("session.debug.state.none")

            else -> fallbackText ?: return
        }
        val title = command.ifEmpty { MyMessageBundle.message("session.debug.state.title") }
        chatSession.conversation.appendSystemMessage(title, text)
    }
}
