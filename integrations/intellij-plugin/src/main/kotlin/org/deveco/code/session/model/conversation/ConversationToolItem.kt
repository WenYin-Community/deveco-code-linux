package org.deveco.code.session.model.conversation

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.deveco.code.acp.AcpToolInputParser

internal typealias ToolItem = ConversationItem.Assistant.ToolItem

internal val ToolItem.outputText: String
    get() = native.renderConversationToolOutput()

internal fun ToolItem.callId(): String = native.toolCallId.value

internal fun ToolItem.name(): String? = AcpToolInputParser.toolNameFromMeta(native._meta)

internal fun ToolItem.status(): ToolCallStatus? = native.status

internal fun ToolItem.content(): List<ToolCallContent> = native.content

internal fun ToolItem.rawInput(): JsonElement? = native.rawInput

internal fun ToolItem.rawOutput(): JsonElement? = native.rawOutput

internal fun ToolItem.locations() = native.locations

internal fun ToolItem.isRunning(): Boolean =
    status() == ToolCallStatus.PENDING || status() == ToolCallStatus.IN_PROGRESS

internal fun ToolItem.failureSummary(): String? {
    if (status() != ToolCallStatus.FAILED) return null
    val rawError = (rawOutput() as? JsonObject)?.get("error")?.errorText()
    return (rawError ?: outputText)
        .lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        ?.replace(Regex("\\s+"), " ")
        ?.takeIf { it.isNotBlank() }
}

internal fun isTodoTool(item: ConversationItem): Boolean = item.toolCall()?.let(::isTodoTool) == true

internal fun isTodoTool(tool: ToolItem): Boolean = tool.name()?.equals("todowrite", ignoreCase = true)
    ?: tool.native.title.contains("todo", ignoreCase = true)

private fun JsonElement.errorText(): String? = when (this) {
    is JsonPrimitive -> contentOrNull
    is JsonObject -> this["message"]?.errorText() ?: this["data"]?.errorText()
    else -> null
}

internal fun reduceConversationToolItem(current: ToolItem, update: SessionUpdate.ToolCallUpdate): ToolItem {
    val mergedNative = current.mergeConversationToolNative(update)
    current.updateNative(
        if (current is ConversationItem.Assistant.ToolItem.Subagent && !current.backgroundMerged) {
            normalizeRunningReceipt(mergedNative)
        } else {
            mergedNative
        },
    )
    return current
}

internal fun mergeConversationToolItem(
    current: ToolItem,
    replacement: ToolItem,
    backgroundMerged: Boolean = replacement.backgroundMerged,
): ToolItem {
    val replacementWithEnvelope = replacement.apply {
        setEnvelope(
            createdAt = current.createdAt,
            completedAt = current.completedAt,
            backgroundMerged = backgroundMerged,
        )
    }
    // A rebuild that carries no kind (snapshot parts persist no ACP kind)
    // cannot reclassify a card the live stream already typed as a file
    // mutation; degrading it would silently drop the card from change capture.
    val keepsFileMutation = current is ConversationItem.Assistant.ToolItem.FileMutation &&
        replacementWithEnvelope is ConversationItem.Assistant.ToolItem.Generic &&
        replacementWithEnvelope.native.kind == null
    if (current::class == replacementWithEnvelope::class || keepsFileMutation) {
        val native = if (keepsFileMutation) {
            replacementWithEnvelope.native.copy(kind = current.native.kind)
        } else {
            replacementWithEnvelope.native
        }
        current.updateNative(native)
        current.setEnvelope(
            createdAt = current.createdAt,
            completedAt = current.completedAt,
            backgroundMerged = backgroundMerged,
        )
        return current
    }
    return replacementWithEnvelope
}

internal fun ConversationItem.Assistant.ToolItem.Subagent.setBackgroundResult(status: ToolCallStatus, body: String) {
    native = native.copy(status = status).withConversationToolOutputText(body)
}

internal fun toolItemFrom(
    native: SessionUpdate.ToolCall,
    createdAt: Long = System.currentTimeMillis(),
    completedAt: Long = 0,
    backgroundMerged: Boolean = false,
): ToolItem = when (AcpToolInputParser.toolNameFromMeta(native._meta)?.lowercase()) {
    "task" ->
        newConversationSubagent(native, createdAt, completedAt, backgroundMerged)

    "read" ->
        ConversationItem.Assistant.ToolItem.Read(native, createdAt, completedAt, backgroundMerged)

    "bash", "shell", "pwsh", "powershell", "cmd" ->
        ConversationItem.Assistant.ToolItem.Shell(native, createdAt, completedAt, backgroundMerged)

    else -> if (isFileMutation(native)) {
        ConversationItem.Assistant.ToolItem.FileMutation(native, createdAt, completedAt, backgroundMerged)
    } else {
        ConversationItem.Assistant.ToolItem.Generic(native, createdAt, completedAt, backgroundMerged)
    }
}

internal fun toolItemFrom(update: SessionUpdate.ToolCallUpdate): ToolItem = toolItemFrom(
    SessionUpdate.ToolCall(
        toolCallId = update.toolCallId,
        title = update.title.orEmpty(),
        kind = update.kind,
        status = update.status,
        content = update.content.orEmpty(),
        locations = update.locations.orEmpty(),
        rawInput = update.rawInput,
        rawOutput = update.rawOutput,
        _meta = update._meta,
    ),
)

private fun ToolItem.mergeConversationToolNative(update: SessionUpdate.ToolCallUpdate): SessionUpdate.ToolCall {
    // An update without a kind keeps the kind the card already carries, so a
    // default Generic update can never degrade a file mutation card.
    val mergedKind = update.kind ?: native.kind
    val mergedMeta = update._meta ?: native._meta
    return native.copy(
        title = update.title ?: native.title,
        kind = mergedKind,
        status = update.status ?: native.status,
        content = update.content ?: native.content,
        rawInput = update.rawInput ?: native.rawInput,
        rawOutput = update.rawOutput ?: native.rawOutput,
        locations = update.locations ?: native.locations,
        _meta = mergedMeta,
    )
}

/** Replaces native copy-on-write; selection caches key tool cards by native reference identity. */
internal fun ToolItem.updateNative(value: SessionUpdate.ToolCall) {
    native = value
}

internal fun ToolItem.isFileEdit(): Boolean = isFileMutation(native)

/**
 * The IDE MCP server publishes its tools with an `ide_` prefix (`ide_create_new_file`,
 * `ide_replace_text_in_file`). Stripping the prefix lets one base name set serve the
 * agent's own tools and the IDE ones; read-only IDE tools such as `open_file_in_editor`
 * are deliberately absent, so a prefix never implies a write.
 */
internal fun normalizeToolName(name: String?): String? = name
    ?.lowercase()
    ?.removePrefix("ide_")

/** Tools whose call arguments alone describe a file write the plugin must record. */
internal val IDE_MCP_WRITE_TOOL_NAMES: Set<String> = setOf("create_new_file", "replace_text_in_file")

internal fun isIdeMcpWriteTool(name: String?): Boolean = normalizeToolName(name) in IDE_MCP_WRITE_TOOL_NAMES

/**
 * One classification entry for tool cards and change collection.
 *
 * The ACP kind is the protocol's own statement about a call, so an `EDIT` kind
 * names a file mutation even when the tool name is outside the plugin's
 * whitelist. The name keeps priority for task/read/shell, whose kinds the
 * engine maps by tool rather than by effect.
 */
internal fun isFileMutation(native: SessionUpdate.ToolCall): Boolean = when (
    normalizeToolName(AcpToolInputParser.toolNameFromMeta(native._meta))
) {
    "task", "read", "bash", "shell", "pwsh", "powershell", "cmd" -> false

    "edit", "write", "apply_patch", "patch", "delete", "delete_file", "remove", "move", "rename",
    "create_new_file", "replace_text_in_file",
    -> true

    else -> native.kind == ToolKind.EDIT
}

private fun newConversationSubagent(
    native: SessionUpdate.ToolCall,
    createdAt: Long,
    completedAt: Long,
    backgroundMerged: Boolean,
): ConversationItem.Assistant.ToolItem.Subagent {
    // A merged card already carries its settle outcome; re-normalizing its dispatch
    // receipt would regress it to running on every snapshot rebuild.
    val normalized = if (backgroundMerged) native else normalizeRunningReceipt(native)
    return ConversationItem.Assistant.ToolItem.Subagent(
        native = normalized,
        createdAt = createdAt,
        completedAt = completedAt,
        backgroundMerged = backgroundMerged,
    )
}

private fun ConversationItem.Assistant.ToolItem.Subagent.normalizeConversationSubagentReceipt() {
    native = normalizeRunningReceipt(native)
}

private fun normalizeRunningReceipt(native: SessionUpdate.ToolCall): SessionUpdate.ToolCall {
    val runningReceipt = native.status == ToolCallStatus.COMPLETED &&
        AcpToolInputParser.toolNameFromMeta(native._meta).equals("task", ignoreCase = true) &&
        AcpToolInputParser.backgroundJobId(native.rawOutput) != null &&
        AcpToolInputParser.parseTaskWrapper(native.renderConversationToolOutput())?.state == "running"
    return if (runningReceipt) native.copy(status = ToolCallStatus.IN_PROGRESS) else native
}

internal interface PrimaryFileLocation {
    val primaryPath: String?
    val primaryLine: Int?
}

private val PATH_LISTING_TOOL_TITLES = listOf("list_directory_tree")

/** Flattens ACP tool content into the plain text consumed by generic cards. */
private fun SessionUpdate.ToolCall.renderConversationToolOutput(): String = renderConversationToolOutput(
    content = content,
    rawOutput = rawOutput,
    toolName = AcpToolInputParser.toolNameFromMeta(_meta),
    title = title,
).orEmpty()

private fun SessionUpdate.ToolCall.withConversationToolOutputText(value: String): SessionUpdate.ToolCall = copy(
    content = listOf(
        ToolCallContent.Content(ContentBlock.Text(value)),
    ),
)

private fun renderConversationToolOutput(
    content: List<ToolCallContent>?,
    rawOutput: Any?,
    toolName: String?,
    title: String?,
): String? {
    val rendered = content.orEmpty().mapNotNull { block ->
        when (block) {
            is ToolCallContent.Content -> when (val value = block.content) {
                is ContentBlock.Text -> value.text
                else -> value.toString()
            }

            is ToolCallContent.Diff -> buildString {
                append(block.path)
                block.newText.takeIf { it.isNotBlank() }?.let { append("\n").append(it) }
            }

            is ToolCallContent.Terminal -> block.terminalId
        }
    }.filter { it.isNotBlank() }.joinToString("\n\n").takeIf { it.isNotBlank() }

    if (toolName?.lowercase() in setOf("bash", "shell", "pwsh", "powershell", "cmd") ||
        PATH_LISTING_TOOL_TITLES.none { title?.endsWith(it) == true }
    ) {
        return rendered
    }
    if (rendered != null) {
        val trimmed = rendered.trim()
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            renderConversationToolJsonOutput(trimmed)?.let { return it }
        }
        return rendered
    }
    renderConversationToolJsonOutput(rawOutput)?.let { return it }
    return rawOutput?.toString()?.takeUnless { it == "{}" }
}

private fun renderConversationToolJsonOutput(rawOutput: Any?): String? {
    val array: JsonArray = when (rawOutput) {
        is JsonArray -> rawOutput

        is List<*> -> {
            val objects = rawOutput.filterIsInstance<JsonObject>()
            if (objects.isEmpty()) return null
            JsonArray(objects)
        }

        is String -> {
            val trimmed = rawOutput.trim()
            if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return null
            try {
                Json.parseToJsonElement(trimmed) as? JsonArray ?: return null
            } catch (_: Exception) {
                return null
            }
        }

        else -> return null
    }
    if (array.isEmpty()) return null
    val pathKeys = listOf("path", "name", "file", "file_path", "filePath")
    return array
        .flatMap { extractConversationToolPaths(it, pathKeys) }
        .takeIf { it.isNotEmpty() }
        ?.joinToString("\n")
}

private fun extractConversationToolPaths(element: JsonElement, pathKeys: List<String>): List<String> {
    if (element !is JsonObject) return listOf(element.toString())
    val result = mutableListOf<String>()
    for (key in pathKeys) {
        val value = element[key]
        if (value is JsonPrimitive) {
            val text = value.contentOrNull
            if (!text.isNullOrBlank()) {
                result.add(text)
                break
            }
        }
    }
    if (result.isEmpty()) {
        element.entries
            .firstOrNull {
                val value = it.value
                value is JsonPrimitive && !value.contentOrNull.isNullOrBlank()
            }
            ?.value
            ?.let { it as JsonPrimitive }
            ?.contentOrNull
            ?.let { result.add(it) }
    }
    val children = element["children"]
    if (children is JsonArray) {
        for (child in children) result.addAll(extractConversationToolPaths(child, pathKeys))
    }
    return result
}
