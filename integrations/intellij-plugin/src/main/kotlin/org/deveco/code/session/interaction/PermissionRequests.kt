package org.deveco.code.session.interaction

import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.PermissionOptionKind
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionRequest
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionUpdate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.MyMessageBundle
import org.deveco.code.attention.AttentionEvent
import org.deveco.code.attention.AttentionRequest
import org.deveco.code.attention.SESSION_ATTENTION_CLEARED_TOPIC
import org.deveco.code.attention.SESSION_ATTENTION_TOPIC
import org.deveco.code.attention.permissionAttentionChoices
import org.deveco.code.attention.permissionToastDetail
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.interaction.InteractionState
import org.deveco.code.session.model.interaction.PermissionInteraction
import org.deveco.code.session.model.interaction.PermissionInteractionOption
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class PermissionRequests(
    private val host: SessionInteractionHost,
    private val autoApprove: () -> Boolean = { false },
) {
    private data class PendingPermission(
        val messageId: String,
        val response: CompletableFuture<RequestPermissionResponse>,
        val options: Map<String, PermissionOption>,
        val toolTitle: String,
        val actionLabel: String?,
        val alwaysScope: String?,
    )

    private val pending = mutableListOf<PendingPermission>()

    val handler: suspend (RequestPermissionRequest) -> RequestPermissionResponse? = ::handle

    internal val pendingCount: Int
        get() = synchronized(pending) { pending.size }

    fun cancelPending() {
        val entries = synchronized(pending) {
            pending.toList().also { pending.clear() }
        }
        entries.forEach { entry ->
            host.conversation.updatePermissionInteraction(entry.messageId) {
                it.copy(state = InteractionState.CANCELLED)
            }
            entry.response.complete(cancelledPermission())
            host.messageBus.syncPublisher(SESSION_ATTENTION_CLEARED_TOPIC).onCleared(entry.messageId)
        }
    }

    suspend fun handle(request: RequestPermissionRequest): RequestPermissionResponse? {
        if (request.sessionId.value != host.sessionId || host.disposed) return null
        // Headless (editor closed mid-turn): the permission card renders into Compose
        // state that persists in this controller even with no UI observing it. The
        // coroutine suspends instead of parking a thread until the user responds or
        // until stop/dispose cancels it.
        if (host.detached) {
            host.log.info("Permission request while headless, suspending for re-attach: ${request.toolCall.title}")
        }
        val toolTitle = request.toolCall.title ?: "unknown"
        host.log.debug(
            "Permission request: tool=$toolTitle, options=${request.options.size}",
        )
        host.capturePermission(request)

        if (request.options.isEmpty()) {
            host.log.debug("No permission options available for $toolTitle, cancelling")
            return cancelledPermission()
        }
        if (autoApprove()) {
            val option = request.options.firstOrNull { it.kind == PermissionOptionKind.ALLOW_ONCE }
                ?: request.options.firstOrNull { it.kind == PermissionOptionKind.ALLOW_ALWAYS }
                ?: request.options.firstOrNull {
                    it.kind != PermissionOptionKind.REJECT_ONCE &&
                        it.kind != PermissionOptionKind.REJECT_ALWAYS
                }
                ?: return cancelledPermission()
            host.log.debug("Auto-approved $toolTitle -> ${option.name}")
            return RequestPermissionResponse(RequestPermissionOutcome.Selected(option.optionId))
        }

        host.log.debug("Showing permission prompt: $toolTitle")
        val result = CompletableFuture<RequestPermissionResponse>()
        val messageId = "permission-${System.nanoTime()}"
        val label = permissionLabel(toolTitle)
        synchronized(pending) {
            pending += PendingPermission(
                messageId = messageId,
                response = result,
                options = request.options.associateBy { it.optionId.value },
                toolTitle = toolTitle,
                actionLabel = label,
                alwaysScope = permissionAlwaysScope(toolTitle, request.toolCall),
            )
        }
        val isSensitive = request.toolCall.title?.contains("RAG", ignoreCase = true) == true ||
            request.toolCall.title?.contains("云端", ignoreCase = true) == true ||
            request.toolCall.title?.contains("上传", ignoreCase = true) == true
        val detail = permissionDetail(request)
        val requestTitle = when {
            isSensitive && label != null -> MyMessageBundle.message(
                "session.permission.request.action.warning.title",
                label,
            )

            isSensitive -> MyMessageBundle.message("session.permission.request.warning.title", toolTitle)

            label != null -> MyMessageBundle.message("session.permission.request.action.title", label)

            else -> MyMessageBundle.message("session.permission.request.title", toolTitle)
        }

        host.updateUi {
            host.appendMessage(
                ConversationItem.system(
                    id = messageId,
                    title = requestTitle,
                    text = detail,
                ),
            )
            host.conversation.addPermissionInteraction(
                PermissionInteraction(
                    id = messageId,
                    state = InteractionState.PENDING,
                    title = requestTitle,
                    message = detail,
                    options = request.options.map { option ->
                        PermissionInteractionOption(
                            id = option.optionId.value,
                            label = translatePermissionOption(option.name),
                            kind = option.kind,
                        )
                    },
                    activityId = host.conversation.interactionActivityId(),
                ),
            )
        }
        // The toast carries the same options as the in-IDE card; the rule title
        // stays the headline and the concrete target renders under it.
        host.messageBus.syncPublisher(SESSION_ATTENTION_TOPIC).onAttention(
            AttentionRequest(
                AttentionEvent.PERMISSION,
                host.sessionId,
                detail = permissionToastDetail(requestTitle, detail),
                requestId = messageId,
                choices = permissionAttentionChoices(request.options) { translatePermissionOption(it) },
            ),
        )
        return try {
            result.awaitCancellable()
        } finally {
            if (host.conversation.permissionInteraction(messageId)?.state == InteractionState.PENDING) {
                host.conversation.updatePermissionInteraction(messageId) {
                    it.copy(state = InteractionState.CANCELLED)
                }
            }
            synchronized(pending) { pending.removeAll { it.response === result } }
            // Answered, cancelled or superseded: the toast must stop offering
            // buttons for a request that can no longer be answered.
            host.messageBus.syncPublisher(SESSION_ATTENTION_CLEARED_TOPIC).onCleared(messageId)
        }
    }

    /** True when [messageId] is still pending and [optionId] is one of its choices. */
    fun hasPendingOption(messageId: String, optionId: String): Boolean = synchronized(pending) {
        pending.any { it.messageId == messageId && it.options.containsKey(optionId) }
    }

    fun select(messageId: String, optionId: String) {
        val entry = synchronized(pending) {
            val index = pending.indexOfFirst { it.messageId == messageId }
            if (index < 0) return
            pending.removeAt(index)
        }
        val option = entry.options[optionId]
        val interaction = host.conversation.permissionInteraction(messageId)
        val interactionOption = interaction?.options?.firstOrNull { it.id == optionId }
        if (option == null || interaction == null || interactionOption == null) {
            entry.response.complete(cancelledPermission())
            return
        }

        if (interactionOption.isReject) {
            host.conversation.updatePermissionInteraction(messageId) {
                it.copy(state = InteractionState.REJECTED, selectedOptionId = optionId)
            }
            val deniedTitle = if (entry.actionLabel != null) {
                MyMessageBundle.message("session.permission.denied.action.title", entry.actionLabel)
            } else {
                MyMessageBundle.message("session.permission.denied.title", entry.toolTitle)
            }
            host.updateUi {
                val message = host.message(messageId) as? ConversationItem.System ?: return@updateUi
                host.replaceMessage(message.copy(title = deniedTitle))
            }
            host.log.debug("User rejected: ${entry.toolTitle}")
            entry.response.complete(RequestPermissionResponse(RequestPermissionOutcome.Cancelled))
            return
        }

        host.conversation.updatePermissionInteraction(messageId) {
            it.copy(state = InteractionState.ACCEPTED, selectedOptionId = optionId)
        }
        val displayName = interactionOption.label
        val successTitle = if (entry.actionLabel != null) {
            MyMessageBundle.message("session.permission.success.action.title", entry.actionLabel, displayName)
        } else {
            MyMessageBundle.message("session.permission.success.title", entry.toolTitle, displayName)
        }
        // "Always allow" persists a per-target rule; say what it covers so a
        // later ask for another target does not read as the same ask repeating.
        val scope = entry.alwaysScope.takeIf { option.name == "Always allow" }
        host.updateUi {
            val message = host.message(messageId) as? ConversationItem.System ?: return@updateUi
            host.replaceMessage(
                message.copy(
                    title = successTitle,
                    text = scope ?: message.text,
                ),
            )
        }
        host.log.debug("User approved: ${entry.toolTitle} -> ${option.name}")
        entry.response.complete(
            RequestPermissionResponse(
                RequestPermissionOutcome.Selected(option.optionId),
            ),
        )
    }
}

internal fun cancelledPermission() = RequestPermissionResponse(RequestPermissionOutcome.Cancelled)

internal fun translatePermissionOption(name: String): String {
    val key = when (name) {
        "Allow once" -> "permission.option.allow_once"
        "Always allow" -> "permission.option.always_allow"
        "Reject" -> "permission.option.reject"
        else -> return name
    }
    return MyMessageBundle.message(key)
}

internal fun permissionDetail(request: RequestPermissionRequest): String {
    val permissionId = request.toolCall.title ?: return ""
    val meta = permissionMetadata(request.toolCall.rawInput)
    fun field(key: String): String? = (meta?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val keys = when (permissionId.lowercase()) {
        "external_directory" -> listOf("parentDir", "filepath")
        "bash", "shell" -> listOf("command")
        "edit", "write", "apply_patch", "read" -> listOf("filepath", "filePath")
        "webfetch" -> listOf("url")
        "grep", "glob" -> listOf("path", "pattern")
        else -> listOf("command", "filepath", "filePath", "path", "url", "parentDir")
    }
    val targets = keys.mapNotNull(::field).distinct()
    val locations = request.toolCall.locations?.mapNotNull { it.path.takeIf(String::isNotBlank) } ?: emptyList()
    val lines = (targets + locations.filterNot { loc -> targets.any { it.contains(loc) || loc.contains(it) } })
        .distinct()
        .take(3)
    if (lines.isEmpty()) return ""
    val scoped = permissionId == "external_directory" &&
        request.options.any { it.name == "Always allow" }
    if (!scoped) return lines.joinToString("\n")
    return (lines + MyMessageBundle.message("session.permission.always.hint.external_directory")).joinToString("\n")
}

internal fun permissionAlwaysScope(permissionId: String, toolCall: SessionUpdate.ToolCallUpdate): String? {
    if (permissionId != "external_directory") return null
    val meta = permissionMetadata(toolCall.rawInput)
    fun field(key: String): String? = (meta?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val dir = field("parentDir") ?: field("filepath") ?: return null
    val separator = if (dir.contains('\\')) "\\" else "/"
    return MyMessageBundle.message(
        "session.permission.always.scope.external_directory",
        dir.trimEnd('\\', '/') + separator + "*",
    )
}

private fun permissionLabel(permissionId: String): String? {
    if (permissionId !in PERMISSION_LABEL_IDS) return null
    return MyMessageBundle.message("session.permission.label.$permissionId")
}

private fun permissionMetadata(rawInput: Any?): JsonObject? {
    val raw = rawInput as? JsonObject ?: return null
    val nested = raw["input"] as? JsonObject ?: return raw
    return JsonObject(raw + nested)
}

private suspend fun <T> CompletableFuture<T>.awaitCancellable(): T = suspendCancellableCoroutine { continuation ->
    whenComplete { value, error ->
        if (error == null) continuation.resume(value) else continuation.resumeWithException(error)
    }
}

private val PERMISSION_LABEL_IDS = setOf(
    "external_directory",
    "bash",
    "shell",
    "edit",
    "write",
    "apply_patch",
    "read",
    "webfetch",
    "grep",
    "glob",
    "doom_loop",
)
