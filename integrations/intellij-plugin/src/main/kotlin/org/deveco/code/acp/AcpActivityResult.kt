package org.deveco.code.acp

import com.agentclientprotocol.model.StopReason
import com.agentclientprotocol.protocol.JsonRpcException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ModelDeletedError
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

    else -> {
        // A model deleted mid-turn (or whose provider was removed) fails the
        // remaining steps with a structured invalidParams error — expected and
        // user-correctable, so the in-chat failure card carries the localized
        // switch-model guidance instead of the raw RPC message. The turn's
        // completed output is kept upstream; only the message differs here.
        val structured = error.structuredPromptError()
        val deletedModelName = ModelDeletedError.name(error)
        val deletedModelMessage = deletedModelName?.let { name ->
            if (name.isEmpty()) {
                MyMessageBundle.message("session.error.modelDeletedUnnamed")
            } else {
                MyMessageBundle.message("session.error.modelDeleted", name)
            }
        }
        ActivityResult.Failed(
            ActivityError(
                name = structured?.name,
                message = deletedModelMessage
                    ?: structured?.message?.takeIf { it.isNotBlank() }
                    ?: error.message?.takeIf { it.isNotBlank() }
                    ?: MyMessageBundle.message("session.error.failed"),
                type = structured?.type,
            ),
        )
    }
}

private data class StructuredPromptError(
    val name: String? = null,
    val message: String? = null,
    val type: String? = null,
)

private fun Throwable.structuredPromptError(): StructuredPromptError? = generateSequence(this) { it.cause }
    .filterIsInstance<JsonRpcException>()
    .firstOrNull()
    ?.data
    ?.structuredPromptError()

private fun JsonElement.structuredPromptError(): StructuredPromptError? {
    val value = this as? JsonObject ?: return null
    val nested = value["error"] as? JsonObject ?: value
    val responseBody = value.contentString("responseBody") ?: nested.contentString("responseBody")
    val parsedBody = responseBody
        ?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    val bodyError = parsedBody?.get("error") as? JsonObject ?: parsedBody
    val result = StructuredPromptError(
        name = nested.contentString("name") ?: bodyError?.contentString("name"),
        message = nested.contentString("message") ?: bodyError?.contentString("message"),
        type = nested.contentString("type") ?: bodyError?.contentString("type"),
    )
    return result.takeUnless {
        it.name == null && it.message == null && it.type == null
    }
}

private fun JsonObject.contentString(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
