package org.deveco.code.session

import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.JsonRpcException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Matches the backend's model-not-found failures — the model, or its whole
 * provider, was deleted mid-turn or between turns — and extracts the model
 * name for the in-chat, user-correctable error message.
 *
 * The ACP JVM SDK converts expected JSON-RPC errors into [AcpExpectedError]
 * before they reach the UI layer, and that type only carries the message
 * text, so both shapes are matched: [JsonRpcException] structurally
 * (JSON-RPC code + data), [AcpExpectedError] by the backend's own
 * "model not found: provider/model" message. Unrelated invalidParams
 * failures (request schema validation and the like) match neither and keep
 * the standard fatal-error presentation.
 */
internal object ModelDeletedError {
    private val namePattern = Regex("model not found: ([^\\s/]+)/([^\\s]+)", RegexOption.IGNORE_CASE)

    /**
     * The deleted model's display name, empty when the error carries no
     * usable IDs (the unnamed variant), or null when [err] is not a
     * model-deleted failure (the standard fatal-error presentation).
     */
    fun name(err: Throwable?): String? {
        if (err == null) return null
        val jsonRpc = err as? JsonRpcException
        if (jsonRpc != null) {
            if (jsonRpc.code != -32602) return null
            if (!jsonRpc.message.orEmpty().contains("model not found", ignoreCase = true)) return null
            val data = jsonRpc.data as? JsonObject
            val provider = (data?.get("providerId") as? JsonPrimitive)?.contentOrNull
            val model = (data?.get("modelId") as? JsonPrimitive)?.contentOrNull
            if (model != null && provider != null) return "$provider/$model"
            return model ?: ""
        }
        val expected = err as? AcpExpectedError ?: return null
        val message = expected.message.orEmpty()
        if (!message.contains("model not found", ignoreCase = true)) return null
        // The message may append a suggestions sentence ("... Did you mean:
        // x?"), and model IDs can contain dots, so strip only a trailing
        // sentence period.
        return namePattern.find(message)?.let { "${it.groupValues[1]}/${it.groupValues[2]}".trimEnd('.') } ?: ""
    }
}
