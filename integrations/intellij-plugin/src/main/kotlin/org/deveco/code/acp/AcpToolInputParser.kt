package org.deveco.code.acp

import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

internal data class ReadRange(val offset: Int?, val limit: Int?)

/** Parsed `<task …>` wrapper around a background subagent notification or receipt. */
internal data class TaskWrapper(val id: String, val state: String, val body: String)

internal data class ChatSessionRef(val sessionID: String, val title: String?, val status: String?)

internal data class LineDiff(val added: Int, val removed: Int) {
    fun isEmpty(): Boolean = added == 0 && removed == 0
    fun format(): String = buildString {
        if (added > 0) append("+").append(added)
        if (removed > 0) {
            if (isNotEmpty()) append(" ")
            append("-").append(removed)
        }
    }
}

internal object AcpToolInputParser {
    private val log = Logger.getInstance(AcpToolInputParser::class.java)

    private val PATH_TAG_REGEX = Regex("<path>([^<]+)</path>")

    private val TASK_WRAPPER_REGEX = Regex(
        "^<task id=\"([^\"]+)\" state=\"([^\"]+)\">\\s*" +
            "(?:<summary>[\\s\\S]*?</summary>\\s*)?" +
            "<(task_result|task_error)>([\\s\\S]*?)</\\3>\\s*</task>$",
    )

    /** Tool name from ACP `_meta.toolName`, the metadata key the backend fills. */
    fun toolNameFromMeta(meta: JsonElement?): String? = (meta as? JsonObject)
        ?.get("toolName")
        ?.let { (it as? JsonPrimitive)?.contentOrNull }
        ?.takeIf { it.isNotBlank() }

    /** Parses the `<task …>` wrapper; [TaskWrapper.id] is the child session id. */
    fun parseTaskWrapper(text: String): TaskWrapper? {
        val trimmed = text.trim()
        val match = TASK_WRAPPER_REGEX.matchEntire(trimmed)
        // A task-looking text that fails the shape (prose around the wrapper,
        // mismatched tags) silently disables the running-card override; leave a
        // trace so field reports are diagnosable.
        if (match == null && trimmed.contains("<task ")) {
            log.debug("parseTaskWrapper: task-like text does not match the wrapper shape (len=${trimmed.length})")
        }
        return match?.let { TaskWrapper(it.groupValues[1], it.groupValues[2], it.groupValues[4]) }
    }

    /** Child session id of a background task tool call, from rawOutput metadata. */
    fun backgroundJobId(rawOutput: Any?): String? {
        val meta = rawOutput.field("metadata") ?: return null
        if (meta.field("background")?.asBool() != true) return null
        return meta.field("jobId")?.asString() ?: meta.field("sessionId")?.asString()
    }

    /**
     * Child session id of a task tool call, from rawOutput metadata, without the
     * background precondition: foreground tasks carry `metadata.sessionId` from
     * the running stage on (the backend includes it in running tool updates),
     * and completed/error states carry it in both variants.
     */
    fun childSessionId(rawOutput: Any?): String? = rawOutput.field("metadata")?.field("sessionId")?.asString()

    /** Session reference of a `read_chat_session` call, from its input and completed metadata. */
    fun chatSessionRef(rawInput: JsonElement?, rawOutput: Any?): ChatSessionRef? {
        val sessionID = (rawInput as? JsonObject)
            ?.get("sessionID")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val metadata = rawOutput.field("metadata")
        return ChatSessionRef(
            sessionID = sessionID,
            title = metadata.field("title").asString(),
            status = metadata.field("status").asString(),
        )
    }

    /** Parent session id of a background task tool call, from rawOutput metadata. */
    fun backgroundParentId(rawOutput: Any?): String? {
        val meta = rawOutput.field("metadata") ?: return null
        if (meta.field("background")?.asBool() != true) return null
        return meta.field("parentSessionId")?.asString()
    }

    /** True for a full-content write without a before-text field. */
    fun isWholeFileWrite(rawInput: Any?): Boolean {
        val values = when (rawInput) {
            is JsonObject -> rawInput
            is Map<*, *> -> rawInput
            else -> return false
        }
        val content = values.asString("content") ?: values.asString("text") ?: values.asString("file_text")
        if (content == null) return false
        return listOf("old_text", "before", "old_string", "oldString", "previous", "old")
            .all { values.asString(it) == null }
    }

    /**
     * Tries to compute line diff stats for an in-place file-edit tool call.
     *
     * We can only do this when the agent passes explicit before/after strings as
     * tool parameters. The heuristic probes a number of well-known key pairs used
     * by OpenCode-style agents (old_text/new_text, before/after,
     * oldString/newString, …). If no pair is present the result is
     * `LineDiff(0, 0)` and the caller should not render a +/- badge.
     */
    fun computeLineDiff(rawInput: Any?): LineDiff? {
        val values = when (rawInput) {
            is JsonObject -> rawInput
            is Map<*, *> -> rawInput
            else -> return null
        }
        val pairs = listOf(
            Triple("old_text", "new_text", null),
            Triple("oldText", "newText", null),
            Triple("before", "after", null),
            Triple("old_string", "new_string", null),
            Triple("oldString", "newString", null),
            Triple("previous", "next", null),
            Triple("old", "new", null),
            // write_file / create_file / whole_file_edit: just content → all added
            Triple(null, "content", "WRITE"),
            Triple(null, "text", "WRITE"),
            Triple(null, "file_text", "WRITE"),
        )
        for ((oldKey, newKey, mode) in pairs) {
            val oldStr = if (oldKey != null) values.asString(oldKey) else ""
            val newStr = values.asString(newKey) ?: continue
            if (oldKey != null && oldStr == null) continue
            if (mode == "WRITE") {
                val added = countLines(newStr)
                if (added > 0) return LineDiff(added, 0)
            }
            val removed = if (oldKey != null && oldStr != null) countLines(oldStr) else 0
            val added = countLines(newStr)
            if (removed > 0 || added > 0) return LineDiff(added, removed)
        }
        return null
    }

    private fun countLines(s: String): Int {
        if (s.isEmpty()) return 0
        // Treat a trailing newline as NOT creating an extra empty line, to match
        // git-style line counts.
        val trimmed = if (s.endsWith('\n') || s.endsWith("\r\n")) s.dropLastWhile { it == '\n' || it == '\r' } else s
        if (trimmed.isEmpty()) return 0
        return trimmed.lineSequence().count()
    }

    private fun Any?.string(name: String): String? = when (
        val value = if (this is JsonObject) {
            this[name]
        } else if (this is Map<*, *>) {
            this[name]
        } else {
            null
        }
    ) {
        is String -> value.takeIf { it.isNotBlank() }
        is JsonPrimitive -> value.contentOrNull?.takeIf { it.isNotBlank() }
        else -> null
    }

    private fun Any?.asString(name: String): String? = this.string(name)

    fun readRange(rawInput: Any?): ReadRange? {
        if (rawInput is JsonObject) {
            val offset = rawInput["offset"]?.jsonPrimitive?.intOrNull?.takeIf { it >= 0 }
            val limit = rawInput["limit"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
            return if (offset != null || limit != null) ReadRange(offset, limit) else null
        }
        val values = rawInput as? Map<*, *> ?: return null

        fun number(name: String): Int? = when (val value = values[name]) {
            is Number -> value.toInt()
            is String -> value.toIntOrNull()
            else -> null
        }

        val offset = number("offset")?.takeIf { it >= 0 }
        val limit = number("limit")?.takeIf { it > 0 }
        return if (offset != null || limit != null) ReadRange(offset, limit) else null
    }

    /**
     * Extracts the file path from a tool call's raw input.
     *
     * The path may be either an absolute path or a path relative to the project.
     * Well-known keys used by OpenCode-style agents are tried in order.
     */
    fun readPath(rawInput: Any?): String? {
        val values = when (rawInput) {
            is JsonObject -> rawInput
            is Map<*, *> -> rawInput
            else -> return null
        }

        fun string(name: String): String? = when (val value = values[name]) {
            is String -> value.takeIf { it.isNotBlank() }
            is JsonPrimitive -> value.contentOrNull?.takeIf { it.isNotBlank() }
            else -> null
        }

        // Section 14: create_new_file-style tools carry the target in
        // pathInProject; without it they offer no path for matching.
        return string("file_path") ?: string("filePath") ?: string("path")
            ?: string("file") ?: string("pathInProject")
    }

    /**
     * Extracts the file path from a tool call's raw output.
     *
     * Prefers the absolute path reported in `metadata.display.path`, falling back
     * to the `<path>...</path>` element embedded in the rendered output text.
     */
    fun readOutputPath(rawOutput: Any?): String? {
        val metadata = rawOutput.field("state").field("metadata") ?: rawOutput.field("metadata")
        val displayPath = metadata
            .field("display")
            .field("path")
            ?.asString()
        if (displayPath != null) return displayPath

        val metadataPath = metadata.field("filepath").asString()
        if (metadataPath != null) return metadataPath

        val outputText = rawOutput.field("output")?.asString()
            ?: rawOutput.field("state").field("output")?.asString()
            ?: return null
        return PATH_TAG_REGEX.find(outputText)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
    }

    /** Whether the write tool reported that its target already existed. */
    fun wroteExistingFile(rawOutput: Any?): Boolean? {
        val metadata = rawOutput.field("state").field("metadata") ?: rawOutput.field("metadata")
        return metadata.field("exists").asBool()
    }

    /** Process exit code reported by shell tools in completed/error metadata. */
    fun shellExitCode(rawOutput: Any?): Int? {
        val metadata = rawOutput.field("state").field("metadata") ?: rawOutput.field("metadata") ?: rawOutput
        return metadata.field("exit").asInt()
            ?: metadata.field("exitCode").asInt()
            ?: metadata.field("exit_code").asInt()
    }

    /** Per-file add/update/delete/move records reported by the patch tool. */
    fun patchedFileTypes(rawOutput: Any?): Map<String, String> {
        val metadata = rawOutput.field("state").field("metadata") ?: rawOutput.field("metadata")
        val files = metadata.field("files") as? JsonArray ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (item in files) {
            val path = item.field("movePath").asString() ?: item.field("filePath").asString() ?: continue
            val type = item.field("type").asString() ?: continue
            result[path] = type
        }
        return result
    }

    private fun Any?.field(name: String): Any? = when (this) {
        is JsonObject -> this[name]
        is Map<*, *> -> this[name]
        else -> null
    }

    private fun Any?.asString(): String? = when (this) {
        is String -> this.takeIf { it.isNotBlank() }
        is JsonPrimitive -> contentOrNull?.takeIf { it.isNotBlank() }
        else -> null
    }

    private fun Any?.asBool(): Boolean? = when (this) {
        is Boolean -> this
        is JsonPrimitive -> booleanOrNull
        else -> null
    }

    private fun Any?.asInt(): Int? = when (this) {
        is Number -> toInt()
        is JsonPrimitive -> intOrNull
        else -> null
    }
}
