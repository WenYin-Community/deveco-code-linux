package org.deveco.code.session.turn

import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.update.TerminalTurnError
import java.util.concurrent.ConcurrentHashMap

/**
 * Terminal errors no active turn accepted.
 *
 * The durable snapshot stays the authority: the handler always asks for a
 * refresh first, then attributes the failure to the activity that owns the real
 * assistant message id. A synthetic live id, or an id no activity can claim,
 * gets one session-level notice instead of a guess pinned to the newest turn.
 */
internal class UnownedTerminalErrorHandler(
    private val sessionId: () -> String,
    private val activityIdForMessage: (String) -> String?,
    private val applyCanonicalTurnResult: (activityId: String, messageId: String, error: ActivityError) -> Boolean,
    private val refreshSnapshot: (String) -> Unit,
    private val addSystemMessage: (String) -> Unit,
    private val log: Logger = Logger.getInstance(UnownedTerminalErrorHandler::class.java),
) {
    /** In-memory only: a duplicate event must not stack identical notices. */
    private val shownKeys = ConcurrentHashMap.newKeySet<String>()

    fun handle(terminal: TerminalTurnError) {
        val error = terminal.error
        val messageId = terminal.messageId
        val key = errorKey(sessionId(), messageId, error)
        if (!shownKeys.add(key)) return
        refreshSnapshot(UNOWNED_REFRESH_REASON)
        val activityId = messageId
            .takeIf { it.isNotBlank() && !it.startsWith(SYNTHETIC_MESSAGE_ID_PREFIX) }
            ?.let(activityIdForMessage)
        if (activityId != null) {
            if (!applyCanonicalTurnResult(activityId, messageId, error)) {
                // The transcript already shows a terminal this read may not
                // refine. Attribute nothing else: a session-level notice would
                // move another turn's failure into this one.
                log.info(
                    "Unowned terminal error already settled: sessionId=${sessionId()}, " +
                        "activityId=$activityId, messageId=$messageId",
                )
            }
            return
        }
        addSystemMessage(error.message ?: error.name ?: UNKNOWN_ERROR)
    }

    /**
     * The canonical read-back never produced a durable terminal. The activity
     * keeps its own result; this only makes the missing terminal visible.
     */
    fun showCanonicalUnavailable(activityId: String, userMessageId: String?) {
        val key = listOf(
            CANONICAL_UNAVAILABLE_KEY,
            sessionId(),
            activityId,
            userMessageId.orEmpty(),
        ).joinToString("|")
        if (!shownKeys.add(key)) return
        addSystemMessage(MyMessageBundle.message("session.error.canonicalUnavailable"))
    }

    fun clear() {
        shownKeys.clear()
    }

    private companion object {
        const val SYNTHETIC_MESSAGE_ID_PREFIX = "error-"
        const val UNKNOWN_ERROR = "unknown error"
        const val UNOWNED_REFRESH_REASON = "unowned-terminal-error"
        const val CANONICAL_UNAVAILABLE_KEY = "canonical-unavailable"
    }
}

internal fun errorKey(sessionId: String, messageId: String, error: ActivityError): String = listOf(
    sessionId,
    messageId,
    error.name.orEmpty(),
    error.message.orEmpty(),
).joinToString("|")
