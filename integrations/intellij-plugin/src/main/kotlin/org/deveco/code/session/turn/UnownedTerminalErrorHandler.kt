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
 * assistant message id. A real id no activity claims yet gets a local Failed
 * assistant placeholder carrying that server id — visible immediately even when
 * the best-effort refresh never lands, and deduplicated by the next snapshot
 * that projects the same failure. Only a synthetic or missing id, which nothing
 * durable ever projects, falls back to one session-level notice.
 */
internal class UnownedTerminalErrorHandler(
    private val sessionId: () -> String,
    private val activityIdForMessage: (String) -> String?,
    private val applyCanonicalTurnResult: (activityId: String, messageId: String, error: ActivityError) -> Boolean,
    private val refreshSnapshot: (String) -> Unit,
    private val addSystemMessage: (String) -> Unit,
    private val appendOrphanFailedAssistant: (messageId: String, errorText: String) -> Unit,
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
        if (messageId.isBlank() || messageId.startsWith(SYNTHETIC_MESSAGE_ID_PREFIX)) {
            // Nothing durable ever projects a synthetic or missing terminal id,
            // so the notice is the only place this failure becomes visible.
            addSystemMessage(error.message ?: error.name ?: UNKNOWN_ERROR)
            return
        }
        val activityId = activityIdForMessage(messageId)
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
        // A real message id cannot be equated with "already shown": the snapshot
        // refresh above is best-effort (failed or empty reads stay silent), so a
        // Failed placeholder carrying the server id keeps the failure visible
        // until a durable snapshot projects it — and deduplicates it away once
        // one does.
        log.info(
            "Unowned terminal error projected locally: " +
                "sessionId=${sessionId()}, messageId=$messageId",
        )
        appendOrphanFailedAssistant(messageId, error.message ?: error.name ?: UNKNOWN_ERROR)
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
