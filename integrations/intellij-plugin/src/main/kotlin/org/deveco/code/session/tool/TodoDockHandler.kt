package org.deveco.code.session.tool

import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.Disposer
import com.intellij.util.messages.MessageBus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.session.model.ChatSession
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.TOOL_BUS_TOPIC
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.deveco.code.session.model.conversation.ToolBusListener
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.content
import org.deveco.code.session.model.conversation.isTodoTool
import org.deveco.code.session.model.conversation.kind
import org.deveco.code.session.model.conversation.locations
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.turn.TurnEvent
import org.deveco.code.session.turn.TurnEventListener
import org.deveco.code.session.turn.subscribeTurnEvents
import org.deveco.code.util.fileNameFromPath

internal enum class TodoDockStatus {
    COMPLETED,
    IN_PROGRESS,
    PENDING,
    CANCELLED,
    ;

    companion object {
        fun fromString(s: String?): TodoDockStatus = when (s?.lowercase()?.replace("-", "_")) {
            "completed", "done" -> COMPLETED
            "in_progress", "inprogress", "running", "active" -> IN_PROGRESS
            "cancelled", "canceled" -> CANCELLED
            else -> PENDING
        }
    }
}

internal data class TodoDockItem(val content: String, val status: TodoDockStatus, val toolItemId: String)

internal fun parseTodoDockItems(tool: ToolItem): List<TodoDockItem> {
    val values = tool.rawInput().todoObject() ?: return emptyList()
    val items = values["todos"] as? JsonArray
        ?: values["tasks"] as? JsonArray
        ?: values["items"] as? JsonArray
        ?: return emptyList()
    val toolItemId = "tool-${tool.callId()}"
    return items.mapNotNull { item ->
        val objectItem = item as? JsonObject ?: return@mapNotNull null
        val content = (objectItem["content"] ?: objectItem["task"] ?: objectItem["description"])
            .primitiveContent()
            ?: return@mapNotNull null
        val status = (objectItem["status"] ?: objectItem["state"]).primitiveContent()
        TodoDockItem(content, TodoDockStatus.fromString(status), toolItemId)
    }
}

internal fun parseTodoDockItems(rawInput: Any?, toolItemId: String): List<TodoDockItem> {
    val values: Map<*, *>? = when (rawInput) {
        is JsonObject -> rawInput

        is Map<*, *> -> rawInput

        is String -> try {
            Json.parseToJsonElement(rawInput) as? JsonObject
        } catch (_: Exception) {
            null
        }

        else -> null
    }
    val todosValue = values?.get("todos") ?: values?.get("tasks") ?: values?.get("items")
    val items: List<*>? = when (todosValue) {
        is JsonArray -> todosValue
        is List<*> -> todosValue
        else -> null
    }
    return items?.mapNotNull { item ->
        val itemMap = when (item) {
            is JsonObject -> item
            is Map<*, *> -> item
            else -> null
        } ?: return@mapNotNull null
        val content = when (val value = itemMap["content"] ?: itemMap["task"] ?: itemMap["description"]) {
            is String -> value
            is JsonPrimitive -> value.contentOrNull
            else -> null
        } ?: return@mapNotNull null
        val status = when (val value = itemMap["status"] ?: itemMap["state"]) {
            is String -> value
            is JsonPrimitive -> value.contentOrNull
            else -> null
        }
        TodoDockItem(content, TodoDockStatus.fromString(status), toolItemId)
    } ?: emptyList()
}

private fun JsonElement?.todoObject(): JsonObject? = when (this) {
    is JsonObject -> this

    is JsonPrimitive -> contentOrNull?.let { raw ->
        try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (_: Exception) {
            null
        }
    }

    else -> null
}

private fun JsonElement?.primitiveContent(): String? = (this as? JsonPrimitive)?.contentOrNull

/** Owns the session TODO dock and its inference state, driven only by committed tool messages. */
internal class TodoDockHandler(
    messageBus: MessageBus,
    private val chatSession: ChatSession,
    private val disposable: Disposable,
) : TurnEventListener {
    private val log = Logger.getInstance(TodoDockHandler::class.java)

    @Volatile
    private var disposed = false
    private var state = TodoDockInference()

    val items: List<TodoDockItem> get() = chatSession.todoDockItems

    init {
        messageBus.connect(disposable).also {
            it.subscribe(TOOL_BUS_TOPIC, ToolBusListener(::schedule))
            it.subscribeTurnEvents(this)
        }
        Disposer.register(disposable) {
            disposed = true
        }
    }

    override fun onTurnEvent(event: TurnEvent) {
        if (event.sessionId != chatSession.id) return
        ApplicationManager.getApplication().invokeLater {
            if (disposed) return@invokeLater
            when (event) {
                is TurnEvent.Started -> resetInference()

                is TurnEvent.Settled -> when {
                    event.result is ActivityResult.Cancelled -> cancelInProgress()

                    !event.refined &&
                        event.submittedFromComposer &&
                        event.result is ActivityResult.Completed &&
                        chatSession.todoDockItems.any { it.status == TodoDockStatus.IN_PROGRESS } &&
                        !lastAgentHasVisibleText() -> cancelInProgress()
                }
            }
        }
    }

    private fun lastAgentHasVisibleText(): Boolean {
        val last = chatSession.conversation.items()
            .lastOrNull { it is ConversationItem.Assistant.Text }
            ?: return false
        return last.text.isNotBlank()
    }

    fun resetInference() {
        state = state.copy(inferredCompleted = emptySet(), inferredActive = -1)
    }

    fun restore(items: List<TodoDockItem>) {
        val normalized = normalizeTodoStatuses(items)
        state = TodoDockInference(baseline = normalized)
        chatSession.todoDockItems = normalized
    }

    fun cancelInProgress() {
        chatSession.todoDockItems = chatSession.todoDockItems.map {
            if (it.status == TodoDockStatus.IN_PROGRESS) it.copy(status = TodoDockStatus.CANCELLED) else it
        }
    }

    private fun schedule(event: ToolBusEvent) {
        if (event.sessionId != chatSession.id) return
        ApplicationManager.getApplication().invokeLater {
            if (disposed) return@invokeLater
            handleSafely(event)
        }
    }

    private fun handleSafely(event: ToolBusEvent) {
        try {
            handle(event as? ToolBusEvent.Updated ?: return)
        } catch (e: Exception) {
            log.warn("Todo tool module failed", e)
        }
    }

    private fun handle(event: ToolBusEvent.Updated) {
        if (isTodoTool(event.after)) {
            val parsed = normalizeTodoStatuses(parseTodoDockItems(event.after))
            if (parsed.isNotEmpty()) {
                state = TodoDockInference(baseline = parsed)
                chatSession.todoDockItems = parsed
            }
            return
        }
        if (state.baseline.isEmpty()) return

        val path = event.after.locations().firstOrNull()?.path
        if (event.after.status() == ToolCallStatus.COMPLETED) {
            val matched = tryInferTodoCompletion(event.after, state)
            if (matched != null) {
                state = state.copy(
                    inferredCompleted = state.inferredCompleted + matched,
                    inferredActive = if (matched == state.inferredActive) -1 else state.inferredActive,
                )
            }
        }
        rebuildDock(path)
    }

    private fun rebuildDock(toolPath: String?) {
        var items = state.baseline.mapIndexed { idx, base ->
            if (idx in state.inferredCompleted) base.copy(status = TodoDockStatus.COMPLETED) else base
        }
        if (items.none { it.status == TodoDockStatus.IN_PROGRESS }) {
            val active = inferTodoActivity(toolPath, items)
            if (active != null) {
                items = active
            } else {
                val lastCompleted = items.indexOfLast { it.status == TodoDockStatus.COMPLETED }
                val frontier = if (lastCompleted >= 0) {
                    (lastCompleted + 1 until items.size).firstOrNull { items[it].status == TodoDockStatus.PENDING }
                        ?: -1
                } else {
                    -1
                }
                if (frontier >= 0) {
                    items = items.mapIndexed { idx, item ->
                        if (idx == frontier) item.copy(status = TodoDockStatus.IN_PROGRESS) else item
                    }
                }
            }
        }
        state = state.copy(inferredActive = items.indexOfFirst { it.status == TodoDockStatus.IN_PROGRESS })
        chatSession.todoDockItems = items
    }
}

private data class TodoDockInference(
    val baseline: List<TodoDockItem> = emptyList(),
    val inferredCompleted: Set<Int> = emptySet(),
    val inferredActive: Int = -1,
)

private fun normalizeTodoStatuses(items: List<TodoDockItem>): List<TodoDockItem> {
    val lastInProgress = items.indexOfLast { it.status == TodoDockStatus.IN_PROGRESS }
    if (lastInProgress < 0) return items
    return items.mapIndexed { idx, item ->
        if (idx < lastInProgress && item.status == TodoDockStatus.IN_PROGRESS) {
            item.copy(status = TodoDockStatus.COMPLETED)
        } else {
            item
        }
    }
}

private fun tryInferTodoCompletion(tool: ToolItem, state: TodoDockInference): Int? {
    val baseline = state.baseline
    val inferredCompleted = state.inferredCompleted
    if (baseline.isEmpty()) return null
    val candidates = baseline.indices.filter {
        it !in inferredCompleted &&
            (baseline[it].status == TodoDockStatus.PENDING || baseline[it].status == TodoDockStatus.IN_PROGRESS)
    }
    if (candidates.isEmpty()) return null

    val completedToolPath = tool.locations().firstOrNull()?.path
    if (!completedToolPath.isNullOrBlank()) {
        val normalizedPath = completedToolPath.replace("\\", "/")
        val matched = candidates.firstOrNull { idx ->
            val todoContent = baseline[idx].content
            todoContent.contains(normalizedPath, ignoreCase = true) ||
                fileNameFromPath(normalizedPath).let { fileName ->
                    fileName.length > 2 && todoContent.contains(fileName, ignoreCase = true)
                }
        }
        if (matched != null) return matched
    }

    val completedToolKind = tool.kind()
    val shellKeywords = listOf("build", "run", "check", "lint", "test", "compile")
    if (completedToolKind == ToolKind.EXECUTE) {
        val completedToolTitle = tool.displayTitle().orEmpty()
        val commandText = completedToolTitle.lowercase()
        val matched = candidates.firstOrNull { idx ->
            val todoContent = baseline[idx].content.lowercase()
            shellKeywords.any { kw -> todoContent.contains(kw) && commandText.contains(kw) }
        }
        if (matched != null) return matched
    }

    if (completedToolKind == ToolKind.EDIT || completedToolKind == ToolKind.DELETE) {
        val completedToolTitle = tool.displayTitle().orEmpty()
        val titleLower = completedToolTitle.lowercase()
        val matched = candidates.firstOrNull { idx ->
            val todoContent = baseline[idx].content.lowercase()
            todoContent.split(" ").filter { it.length > 3 }.any { word ->
                titleLower.contains(word)
            }
        }
        if (matched != null) return matched
    }
    return null
}

private fun inferTodoActivity(toolPath: String?, baseline: List<TodoDockItem>): List<TodoDockItem>? {
    if (toolPath.isNullOrBlank() || baseline.isEmpty()) return null
    val segments = toolPath.replace("\\", "/").split('/').filter { it.length > 2 }
    if (segments.isEmpty()) return null
    val cursor = baseline.indexOfFirst { it.status == TodoDockStatus.IN_PROGRESS }
        .takeIf { it >= 0 }
        ?: baseline.indexOfFirst { it.status == TodoDockStatus.PENDING }
    if (cursor < 0) return null

    for (idx in cursor until baseline.size) {
        if (baseline[idx].status != TodoDockStatus.PENDING) continue
        val content = baseline[idx].content
        val unambiguous = segments.filter { seg ->
            content.contains(seg, ignoreCase = true) &&
                baseline.indices.none { other ->
                    other != idx && baseline[other].content.contains(seg, ignoreCase = true)
                }
        }
        if (unambiguous.isEmpty()) continue
        return baseline.mapIndexed { i, item ->
            when {
                i == idx -> item.copy(status = TodoDockStatus.IN_PROGRESS)

                i in cursor until idx && item.status == TodoDockStatus.PENDING ->
                    item.copy(status = TodoDockStatus.COMPLETED)

                else -> item
            }
        }
    }
    return null
}
