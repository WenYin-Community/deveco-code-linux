package org.deveco.code.attention

import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.IncompleteReason

/**
 * Maps one prompt result to the notification event, or null when the turn
 * should stay silent.
 *
 * The result is the same [ActivityResult] the session UI consumes, so the two
 * surfaces cannot disagree: a refusal or a token/request limit is an incomplete
 * turn (ERROR here), and a user stop is a cancellation (silent). Turns whose
 * session was closed mid-prompt never reach this function.
 */
internal fun attentionEventFor(result: ActivityResult): AttentionEvent? = when (result) {
    ActivityResult.Completed -> AttentionEvent.DONE

    is ActivityResult.Failed -> AttentionEvent.ERROR

    is ActivityResult.Incomplete -> when (result.reason) {
        IncompleteReason.MAX_TOKENS,
        IncompleteReason.MAX_TURN_REQUESTS,
        IncompleteReason.OUTPUT_LENGTH,
        IncompleteReason.REFUSED,
        -> AttentionEvent.ERROR

        IncompleteReason.UNKNOWN -> AttentionEvent.DONE
    }

    is ActivityResult.Cancelled,
    ActivityResult.Running,
    ActivityResult.Unknown,
    -> null
}
