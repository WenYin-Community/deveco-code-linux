package org.deveco.code.session.tool

import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.content
import org.deveco.code.session.model.conversation.isFileEdit
import org.deveco.code.session.model.conversation.isIdeMcpWriteTool
import org.deveco.code.session.model.conversation.locations
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.status
import org.deveco.code.util.TextFileSnapshot
import org.deveco.code.util.readTextFileSnapshot
import java.nio.file.Path
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Computes reliable per-file +A/-D line counts for edit tool calls.
 *
 * Ported from DevEcoGenie's `AcpJsonRpcClient` snapshot/diff engine. Protocol
 * counts are trusted when the backend reports them (`metadata.filediff`/`files`,
 * explicit `oldText`/`newText`, or `oldString`/`newString`); otherwise the file
 * is snapshotted before the edit and re-read after completion to compute a real
 * LCS diff. Snapshotting runs on the initial/pending tool event so it still
 * covers the "always allow" path where no permission request is ever raised.
 * When a reliable count is impossible (file too large, unreadable, or moved)
 * the result is `Changed` represented as `-1`, never a fabricated number.
 */
internal class ToolEditTracker(private val sessionId: String, private val workingDirectory: String) {
    /**
     * [beforeText]/[afterText] are the complete file contents around the tool
     * call when the tracker could read them. They are deliberately separate
     * from the line counts: a protocol diff may only describe one hunk, and a
     * hunk is never safe to write back as if it were the whole file.
     */
    data class FileEdit(
        val path: String,
        val additions: Int,
        val deletions: Int,
        val beforeText: String? = null,
        val afterText: String? = null,
        val beforeExists: Boolean? = null,
        val afterExists: Boolean? = null,
        val isMove: Boolean = false,
        val originalPath: String? = null,
    ) {
        val hasFullText: Boolean
            get() {
                val before = beforeExists ?: return false
                val after = afterExists ?: return false
                return (!before || beforeText != null) && (!after || afterText != null)
            }
    }

    private data class Snapshot(
        val path: Path?,
        val displayPath: String,
        /** Null when the pre-write existence could not be determined. */
        val exists: Boolean?,
        val text: String?,
    )

    private val snapshots = ConcurrentHashMap<String, MutableMap<String, Snapshot>>()

    fun parseEdits(tool: ConversationItem.Assistant.ToolItem.FileMutation): List<FileEdit> {
        val edits = LinkedHashMap<String, IntArray>()
        val moves = LinkedHashMap<String, String>()
        val content = tool.content()
        val rawInput = tool.rawInput()
        val rawOutput = tool.rawOutput()
        val locations = tool.locations()

        parseMetadataFileEdits(rawOutput, edits, moves)

        if (edits.isEmpty()) {
            for (block in content) {
                if (block is ToolCallContent.Diff) {
                    val p = block.path.takeIf { it.isNotBlank() } ?: continue
                    mergeEdit(edits, p, diffLineCounts(block.oldText, block.newText))
                }
            }
        }

        val inputPath = firstNonBlank(
            locations.firstOrNull()?.path,
            rawInput.str("filePath"),
            rawInput.str("filepath"),
            rawInput.str("path"),
            rawInput.str("pathInProject"),
        )
        if (edits.isEmpty() && tool.isFileEdit() && inputPath != null) {
            val oldStr = rawInput.str("oldString") ?: rawInput.str("oldText")
            val newStr = rawInput.str("newString") ?: rawInput.str("newText")
            if (oldStr != null || newStr != null) {
                mergeEdit(edits, inputPath, diffLineCounts(oldStr, newStr))
            } else if (rawInput.has("content") || rawInput.has("text") || rawInput.has("file_text")) {
                mergeEdit(edits, inputPath, intArrayOf(-1, -1))
            } else if (isIdeMcpWriteTool(tool.name())) {
                // `create_new_file` without `text` carries only its target. The call
                // still creates the file, so the path must enter the result for the
                // pending capture to snapshot the pre-write state; the count stays
                // unknown. Scoped to the explicit IDE MCP write tools so a call that
                // merely mentions a path never becomes a phantom entry.
                mergeEdit(edits, inputPath, intArrayOf(-1, -1))
            }
        }
        if (edits.isEmpty() && tool.isFileEdit()) {
            parsePatchEdits(rawInput.str("patchText"), edits, moves)
        }
        if (edits.isEmpty() && tool.isFileEdit()) {
            for (loc in locations) {
                val p = loc.path.takeIf { it.isNotBlank() } ?: continue
                // A path without a diff is not proof that the file did not
                // change. Keep it in the result so the snapshot/card knows the
                // path, but make the count explicitly unknown.
                edits.putIfAbsent(p, intArrayOf(-1, -1))
            }
        }
        return edits.map { (p, c) ->
            FileEdit(
                p,
                c[0],
                c[1],
                isMove = p in moves,
                originalPath = moves[p],
            )
        }
    }

    fun capture(tool: ConversationItem.Assistant.ToolItem.FileMutation, edits: List<FileEdit>) {
        val toolCallId = tool.callId()
        if (toolCallId.isBlank() || edits.isEmpty()) return
        val key = snapshotKey(toolCallId)
        snapshots.computeIfAbsent(key) {
            ConcurrentHashMap<String, Snapshot>().apply {
                for (edit in edits) {
                    val resolved = resolvePath(edit.path)
                    val file = readFile(resolved)
                    put(edit.path, Snapshot(resolved, edit.path, file?.exists, file?.text))
                }
            }
        }
    }

    /**
     * Backup snapshot taken at permission-request time, for the case where the
     * initial tool_call event did not yet carry edit paths (so [capture] missed)
     * and "always allow" later means no permission is ever raised. Idempotent:
     * a snapshot already taken at tool_call time is left untouched.
     */
    fun captureFromPermission(tool: ConversationItem.Assistant.ToolItem.FileMutation) {
        val toolCallId = tool.callId()
        if (toolCallId.isBlank()) return
        val key = snapshotKey(toolCallId)
        if (snapshots.containsKey(key)) return
        val edits = parseEdits(tool)
        if (edits.isNotEmpty() && tool.isFileEdit()) capture(tool, edits)
    }

    fun resolve(tool: ConversationItem.Assistant.ToolItem.FileMutation, parsed: List<FileEdit>): List<FileEdit> {
        val key = snapshotKey(tool.callId())
        val snaps = snapshots.remove(key)
        if (snaps.isNullOrEmpty()) return fillFromExactReplacement(tool, parsed)
        val protocolPrecise = protocolCountsPrecise(tool)
        val byPath = parsed.associateBy { it.path }.toMutableMap()
        val resolved = ArrayList<FileEdit>()
        for ((_, snap) in snaps) {
            val edit = byPath.remove(snap.displayPath)
            val current = readFile(snap.path)
            val beforeText = if (snap.exists == true) snap.text else null
            val afterText = if (current?.exists == true) current.text else null
            // A missing side is known content (""), while an unreadable or
            // binary side is unknown. Never collapse those two into "deleted".
            val beforeKnown = snap.exists != null && (snap.exists == false || snap.text != null)
            val afterKnown = current != null && (current.exists == false || current.text != null)
            val counts = when {
                protocolPrecise && edit != null -> intArrayOf(edit.additions, edit.deletions)
                beforeKnown && afterKnown -> diffLineCounts(beforeText.orEmpty(), afterText.orEmpty())
                edit != null -> intArrayOf(edit.additions, edit.deletions)
                else -> intArrayOf(-1, -1)
            }
            resolved.add(
                FileEdit(
                    path = snap.displayPath,
                    additions = counts[0],
                    deletions = counts[1],
                    beforeText = beforeText,
                    afterText = afterText,
                    beforeExists = snap.exists,
                    afterExists = current?.exists,
                    isMove = edit?.isMove == true,
                    originalPath = edit?.originalPath,
                ),
            )
        }
        resolved.addAll(byPath.values)
        return fillFromExactReplacement(tool, resolved)
    }

    fun discard(tool: ConversationItem.Assistant.ToolItem.FileMutation) {
        snapshots.remove(snapshotKey(tool.callId()))
    }

    fun clear() {
        snapshots.clear()
    }

    private fun protocolCountsPrecise(tool: ConversationItem.Assistant.ToolItem.FileMutation): Boolean {
        val metadata = tool.rawOutput().field("metadata")
        if (metadata.has("filediff") || metadata.has("files")) return true
        for (block in tool.content()) {
            if (block is ToolCallContent.Diff &&
                (block.oldText != null || block.newText.isNotBlank())
            ) {
                return true
            }
        }
        val rawInput = tool.rawInput()
        return rawInput.has("oldString") || rawInput.has("newString") ||
            rawInput.has("oldText") || rawInput.has("newText") ||
            !rawInput.str("patchText").isNullOrBlank()
    }

    private fun snapshotKey(toolCallId: String): String = "$sessionId\u0000$toolCallId"

    private fun resolvePath(pathValue: String): Path? = try {
        var path = Path.of(pathValue)
        if (!path.isAbsolute) {
            val dir = Path.of(workingDirectory).toAbsolutePath().normalize()
            path = dir.resolve(path)
        }
        path.toAbsolutePath().normalize()
    } catch (_: Exception) {
        null
    }

    private data class TextFile(val exists: Boolean, val text: String?)

    private data class ExactReplacement(val path: String?, val old: String, val new: String, val all: Boolean)

    /**
     * Fast edit tools can finish before the queued pending event reads the file.
     * The completed call still carries a literal replacement, so the current
     * file can prove both full sides when that replacement occurs exactly once.
     */
    private fun fillFromExactReplacement(
        tool: ConversationItem.Assistant.ToolItem.FileMutation,
        edits: List<FileEdit>,
    ): List<FileEdit> {
        if (tool.status() != ToolCallStatus.COMPLETED) return edits
        val replacement = exactReplacement(tool) ?: return edits
        val replacementPath = replacement.path?.let(::resolvePath)
        return edits.map { edit ->
            if (edit.hasFullText || edit.isMove) return@map edit
            val path = resolvePath(edit.path) ?: return@map edit
            if (replacementPath != null && replacementPath != path) return@map edit
            val current = readFile(path) ?: return@map edit
            if (!current.exists) return@map edit
            val after = current.text ?: return@map edit
            val before = reverseReplacement(after, replacement) ?: return@map edit
            val counts = diffLineCounts(before, after)
            edit.copy(
                additions = counts[0].takeIf { it >= 0 } ?: edit.additions,
                deletions = counts[1].takeIf { it >= 0 } ?: edit.deletions,
                beforeText = before,
                afterText = after,
                beforeExists = true,
                afterExists = true,
            )
        }
    }

    private fun exactReplacement(tool: ConversationItem.Assistant.ToolItem.FileMutation): ExactReplacement? {
        val input = tool.rawInput() as? JsonObject ?: return null
        if ((input["regex"] as? JsonPrimitive)?.booleanOrNull == true) return null
        val pair = listOf(
            "oldString" to "newString",
            "oldText" to "newText",
            "old_string" to "new_string",
            "old_text" to "new_text",
        ).firstNotNullOfOrNull { (oldKey, newKey) ->
            val old = (input[oldKey] as? JsonPrimitive)?.contentOrNull
            val new = (input[newKey] as? JsonPrimitive)?.contentOrNull
            if (old == null || new == null) null else old to new
        } ?: return null
        if (pair.first.isEmpty() || pair.second.isEmpty() || pair.first == pair.second) return null
        val path = firstNonBlank(
            input.str("filePath"),
            input.str("filepath"),
            input.str("path"),
            input.str("pathInProject"),
        )
        val all = (input["replaceAll"] as? JsonPrimitive)?.booleanOrNull == true
        return ExactReplacement(path, pair.first, pair.second, all)
    }

    private fun reverseReplacement(after: String, replacement: ExactReplacement): String? {
        // `replaceAll` cannot tell which occurrences of `new` were produced by
        // this call and which were already present, so `after.replace(new, old)`
        // can invent a before side that never existed. Without a captured
        // snapshot the edit must stay hunk-only and never become reversible.
        if (replacement.all) return null
        val index = after.indexOf(replacement.new)
        if (index < 0) return null
        if (after.indexOf(replacement.new, index + replacement.new.length) >= 0) return null
        return after.substring(0, index) + replacement.old + after.substring(index + replacement.new.length)
    }

    private fun readFile(path: Path?): TextFile? = when (val snapshot = readTextFileSnapshot(path)) {
        TextFileSnapshot.Missing -> TextFile(false, null)
        is TextFileSnapshot.Text -> TextFile(true, snapshot.value)
        TextFileSnapshot.BinaryOrOversized -> TextFile(true, null)
        TextFileSnapshot.Unreadable -> null
    }

    private fun parseMetadataFileEdits(
        rawOutput: JsonElement?,
        edits: LinkedHashMap<String, IntArray>,
        moves: MutableMap<String, String>,
    ) {
        val metadata = rawOutput.field("metadata")
        val files = metadata.array("files")
        if (files != null) {
            for (item in files) {
                val file = item.obj() ?: continue
                val movePath = file.str("movePath")
                val filePath = firstNonBlank(file.str("filePath"), file.str("file"))
                val p = firstNonBlank(movePath, filePath) ?: continue
                if (movePath != null && filePath != null && movePath != filePath) moves[p] = filePath
                val additions = file.int("additions") ?: continue
                val deletions = file.int("deletions") ?: continue
                mergeEdit(edits, p, intArrayOf(additions, deletions))
            }
        }
        val fileDiff = metadata.obj("filediff")
        val diffPath = firstNonBlank(fileDiff.str("file"), fileDiff.str("filePath"))
        val additions = fileDiff.int("additions")
        val deletions = fileDiff.int("deletions")
        if (diffPath != null && additions != null && deletions != null) {
            mergeEdit(edits, diffPath, intArrayOf(additions, deletions))
        }
    }

    private fun parsePatchEdits(
        patchText: String?,
        edits: LinkedHashMap<String, IntArray>,
        moves: MutableMap<String, String>,
    ) {
        if (patchText.isNullOrBlank()) return
        var currentPath: String? = null
        for (line in patchText.split("\\R".toRegex())) {
            when {
                line.startsWith("*** Add File: ") || line.startsWith("*** Update File: ") ||
                    line.startsWith("*** Delete File: ") -> {
                    val path = line.substring(line.indexOf(':') + 1).trim()
                    currentPath = path
                    edits.putIfAbsent(
                        path,
                        if (line.startsWith("*** Delete File: ")) intArrayOf(-1, -1) else intArrayOf(0, 0),
                    )
                }

                currentPath != null && line.startsWith("*** Move to: ") -> {
                    val moved = line.substring(line.indexOf(':') + 1).trim()
                    val original = currentPath
                    val counts = edits.remove(currentPath)
                    if (counts != null) mergeEdit(edits, moved, counts)
                    if (original != moved) moves[moved] = original
                    currentPath = moved
                }

                currentPath != null && line.startsWith("+") && !line.startsWith("+++") ->
                    mergeEdit(edits, currentPath, intArrayOf(1, 0))

                currentPath != null && line.startsWith("-") && !line.startsWith("---") ->
                    mergeEdit(edits, currentPath, intArrayOf(0, 1))
            }
        }
    }

    private fun mergeEdit(edits: LinkedHashMap<String, IntArray>, path: String, delta: IntArray) {
        val counts = edits.computeIfAbsent(path) { intArrayOf(0, 0) }
        if (delta[0] < 0 || delta[1] < 0) {
            counts[0] = -1
            counts[1] = -1
            return
        }
        if (counts[0] < 0 || counts[1] < 0) return
        counts[0] += delta[0]
        counts[1] += delta[1]
    }

    private fun firstNonBlank(vararg values: String?): String? = values.firstOrNull { it != null && it.isNotBlank() }

    private fun JsonElement?.field(name: String): JsonElement? = (this as? JsonObject)?.get(name)

    private fun JsonElement?.has(name: String): Boolean = field(name) != null

    private fun JsonElement?.str(name: String): String? = field(name).str()

    private fun JsonElement?.int(name: String): Int? = (field(name) as? JsonPrimitive)?.intOrNull

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject

    private fun JsonElement?.array(name: String): JsonArray? = field(name) as? JsonArray

    private fun JsonElement?.obj(name: String): JsonObject? = field(name) as? JsonObject

    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    companion object {
        private const val MAX_LCS_COMPARISONS = 2_000_000L

        internal fun diffLineCounts(oldText: String?, newText: String?): IntArray {
            val oldLines = lines(oldText)
            val newLines = lines(newText)
            val comparisons = oldLines.size.toLong() * newLines.size.toLong()
            if (comparisons > MAX_LCS_COMPARISONS) return intArrayOf(-1, -1)
            val lengths = IntArray(newLines.size + 1)
            var diagonal = 0
            for (oldLine in oldLines) {
                for (i in 1..newLines.size) {
                    val previous = lengths[i]
                    lengths[i] = if (oldLine == newLines[i - 1]) {
                        diagonal + 1
                    } else {
                        maxOf(lengths[i], lengths[i - 1])
                    }
                    diagonal = previous
                }
            }
            val common = lengths[newLines.size]
            return intArrayOf(newLines.size - common, oldLines.size - common)
        }

        private fun lines(text: String?): List<String> = when {
            text.isNullOrEmpty() -> emptyList()
            text.endsWith("\r\n") -> text.dropLast(2).lines()
            text.endsWith("\n") || text.endsWith("\r") -> text.dropLast(1).lines()
            else -> text.lines()
        }
    }
}
