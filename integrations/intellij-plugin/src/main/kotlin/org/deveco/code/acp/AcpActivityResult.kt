package org.deveco.code.acp

import com.agentclientprotocol.model.StopReason
import kotlinx.coroutines.CancellationException
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.IncompleteReason

/** Maps the protocol's terminal result into the session domain model. */
internal fun StopReason.toActivityResult(): ActivityResult = when (this) {
    StopReason.END_TURN -> ActivityResult.Completed
    StopReason.MAX_TOKENS -> ActivityResult.Incomplete(IncompleteReason.MAX_TOKENS)
    StopReason.MAX_TURN_REQUESTS -> ActivityResult.Incomplete(IncompleteReason.MAX_TURN_REQUESTS)
    StopReason.REFUSAL -> ActivityResult.Incomplete(IncompleteReason.REFUSED)
    StopReason.CANCELLED -> ActivityResult.Cancelled()
}

internal fun promptActivityResult(
    error: Throwable?,
    stopReason: StopReason?,
    sessionClosed: Boolean = false,
): ActivityResult = when {
    error == null -> stopReason?.toActivityResult() ?: ActivityResult.Completed

    error is CancellationException -> ActivityResult.Cancelled(
        ActivityError(
            name = error::class.java.simpleName,
            message = error.message?.takeIf { it.isNotBlank() },
        ),
    )

    sessionClosed -> ActivityResult.Completed

    else -> ActivityResult.Failed(
        ActivityError(
            message = error.message?.takeIf { it.isNotBlank() }
                ?: MyMessageBundle.message("session.error.failed"),
        ),
    )
}
