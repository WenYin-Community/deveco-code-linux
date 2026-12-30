package org.deveco.code.session.model.prompt

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.FileReference
import org.deveco.code.util.fileNameFromPath
import java.io.File

private val promptDraftLog = Logger.getInstance(PromptDraft::class.java)
private const val CODE_PREVIEW_THRESHOLD_LINES = 500

/**
 * One complete editable prompt input. The composer is the main editor, while bridge and
 * navigation entry points can assemble the same model without sharing composer state.
 * Context is stored directly as PromptPart. Attachment identity lives in the PromptPart;
 * only transient UI markers and thumbnails are kept separately.
 *
 * The text body is deliberately a separate field. Context order is preserved among contexts.
 * The composer also remembers whether the first context was added before any text, so slash
 * commands stay literal when a file reference precedes them.
 */
@Stable
internal class PromptDraft {
    var text: String by mutableStateOf("")
    private var contextBeforeText by mutableStateOf(false)

    val parts: SnapshotStateList<PromptPart> = mutableStateListOf()
    private val attachmentThumbnails = mutableStateMapOf<String, ByteArray>()

    val attachments: List<PromptPart>
        get() = parts.filter(::isAttachment)

    val hasAttachments: Boolean
        get() = attachments.isNotEmpty()

    val fileReferences: List<FileReference>
        get() = parts.mapNotNull(::partFileReference)

    val hasContent: Boolean
        get() = text.isNotBlank() || parts.isNotEmpty()

    val textFollowsContext: Boolean
        get() = contextBeforeText

    /** Resource attachments whose MIME type the backend cannot inline as text. */
    fun unsupportedAttachmentNames(): List<String> = attachments.mapNotNull { part ->
        if (part !is PromptPart.Resource) return@mapNotNull null
        if (isTextLikeMimeType(part.mimeType.orEmpty())) return@mapNotNull null
        "${part.name ?: part.uri} (${part.mimeType})"
    }

    /** Transport text: file reference contents followed by the typed body. */
    fun transportText(): String {
        val parts = mutableListOf<String>()
        parts.addAll(fileReferences.mapNotNull(::readFileReferenceContent))
        val body = text.trim()
        if (body.isNotEmpty()) parts.add(body)
        return parts.joinToString("\n\n")
    }

    /**
     * Advice shown when some attachments cannot be sent as text. These are the names + MIME
     * types the plugin knows will produce a zero-token ACP response, so callers can
     * short-circuit instead of spending a round-trip that will fail. See
     * debug-attachment-no-response.md for the underlying evidence (ACP stopReason=END_TURN,
     * inputTokens=0, outputTokens=0).
     */
    fun unsupportedAttachmentAdvice(): String? {
        val unsupported = unsupportedAttachmentNames()
        if (unsupported.isEmpty()) return null
        val listed = unsupported.joinToString(", ")
        val textAndImageNames = attachments
            .filter {
                it is PromptPart.Image ||
                    (it is PromptPart.Resource && isTextLikeMimeType(it.mimeType.orEmpty()))
            }
            .joinToString(", ") { it.promptName().orEmpty() }
        return if (textAndImageNames.isNotEmpty()) {
            MyMessageBundle.message("session.error.attachmentUnsupportedPartial", listed, textAndImageNames)
        } else {
            MyMessageBundle.message("session.error.attachmentUnsupported", listed)
        }
    }

    fun addText(value: String) {
        text = value
    }

    fun addContextPart(part: PromptPart) {
        if (parts.isEmpty() && text.isBlank()) contextBeforeText = true
        mergeContextPart(part)
    }

    private fun mergeContextPart(part: PromptPart): PromptPart? {
        if (part is PromptPart.Text) return null
        val index = parts.indexOfFirst { sameContextSlot(it, part) }
        if (index < 0) {
            parts += part
            return part
        }
        val existing = parts[index]
        if (contextSlotPriority(part) > contextSlotPriority(existing)) {
            parts[index] = part
            return part
        }
        return existing
    }

    fun addFileMention(reference: FileReference) {
        val range = reference.takeIf { it.hasLineRange }?.let { it.startLine..it.endLine }
        addContextPart(
            PromptPart.ResourceLink(
                uri = pathToPromptUri(reference.path, range),
                name = reference.fileName,
            ),
        )
    }

    fun addFileMention(path: String) {
        addContextPart(
            PromptPart.ResourceLink(
                uri = pathToPromptUri(path),
                name = promptFileName(path),
            ),
        )
    }

    fun addFileAttachment(path: String, name: String, mimeType: String, content: String) {
        addContextPart(
            PromptPart.Resource.Text(
                uri = pathToPromptUri(path),
                text = content,
                name = name,
                mimeType = mimeType,
            ),
        )
    }

    fun addEditorSelection(path: String, startLine: Int, endLine: Int, selectedText: String) {
        require(selectedText.isNotEmpty()) { "Editor selection snapshot cannot be empty" }
        require(startLine > 0 && endLine >= startLine) { "Editor selection line range is invalid" }
        addContextPart(
            PromptPart.Resource.Text(
                uri = pathToPromptUri(path, startLine..endLine),
                text = selectedText,
                name = promptFileName(path),
            ),
        )
    }

    fun addImageAttachment(path: String, name: String, mimeType: String): PromptPart.Image {
        val image = PromptPart.Image(path, name, mimeType)
        return mergeContextPart(image) as? PromptPart.Image ?: image
    }

    fun addFileReference(reference: FileReference) {
        val selectedText = reference.selectedText
        if (reference.hasLineRange && !selectedText.isNullOrEmpty()) {
            addEditorSelection(reference.path, reference.startLine, reference.endLine, selectedText)
        } else {
            addFileMention(reference)
        }
    }

    fun removeAttachmentAt(index: Int) {
        val targets = parts.withIndex().filter { isAttachment(it.value) }
        targets.getOrNull(index)?.let {
            parts.removeAt(it.index)
            attachmentPath(it.value)?.let(attachmentThumbnails::remove)
        }
    }

    fun removeAttachmentByPath(path: String): Boolean {
        val index = parts.indexOfFirst { isAttachment(it) && attachmentPath(it) == path }
        if (index < 0) return false
        parts.removeAt(index)
        attachmentThumbnails.remove(path)
        return true
    }

    fun updateImageThumbnail(path: String, thumbnail: ByteArray) {
        attachmentThumbnails[path] = thumbnail
    }

    fun attachmentThumbnail(path: String): ByteArray? = attachmentThumbnails[path]

    fun removeFileReference(reference: FileReference) {
        val index = parts.indexOfFirst { isFileReference(it) && partPath(it) == reference.path }
        if (index >= 0) parts.removeAt(index)
    }

    fun clearFileReferences() {
        parts.removeAll(::isFileReference)
    }

    fun clearContext() {
        parts.clear()
        attachmentThumbnails.clear()
        contextBeforeText = false
    }

    fun clear() {
        text = ""
        clearContext()
    }

    /** Combines typed text and context parts from two drafts without mutating either. */
    fun mergedWith(other: PromptDraft): PromptDraft = PromptDraft().apply {
        text = listOf(this@PromptDraft.text.trim(), other.text.trim())
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
        contextBeforeText = this@PromptDraft.contextBeforeText || other.contextBeforeText
        parts.addAll(this@PromptDraft.parts)
        parts.addAll(other.parts)
    }

    /**
     * Detached copy used when the original draft must survive a failed send.
     * [PromptTurn.submit] consumes its draft's context, so an edit preview keeps
     * the user's inputs while the copy travels through admission and dispatch.
     */
    fun detachedCopy(): PromptDraft = PromptDraft().apply {
        text = this@PromptDraft.text
        contextBeforeText = this@PromptDraft.contextBeforeText
        parts.addAll(this@PromptDraft.parts)
        attachmentThumbnails.putAll(this@PromptDraft.attachmentThumbnails)
    }

    fun snapshot(
        referencePaths: Collection<String> = fileReferences.map { it.path },
        expandedTextSnapshot: String? = null,
    ): Prompt = Prompt(
        buildList {
            val cleanText = stripAtPathRefs(text, referencePaths)
            val cleanParts = parts.toList()
            if (contextBeforeText) {
                addAll(cleanParts)
                if (cleanText.isNotEmpty()) add(PromptPart.Text(cleanText))
            } else {
                if (cleanText.isNotEmpty()) add(PromptPart.Text(cleanText))
                addAll(cleanParts)
            }
        },
        expandedTextSnapshot,
    )

    fun restore(prompt: Prompt) {
        restore(prompt, includeUnsupportedAttachments = true)
    }

    fun restoreForEdit(prompt: Prompt) {
        restore(prompt, includeUnsupportedAttachments = false)
    }

    private fun restore(prompt: Prompt, includeUnsupportedAttachments: Boolean) {
        // Collapse text parts into the body while retaining whether context led the prompt.
        val visiblePrompt = prompt.userVisible
        text = visiblePrompt.text
        parts.clear()
        contextBeforeText = visiblePrompt.parts.indexOfFirst { it is PromptPart.Text }
            .let { textIndex ->
                val contextIndex = visiblePrompt.parts.indexOfFirst { it !is PromptPart.Text }
                contextIndex >= 0 && (textIndex < 0 || contextIndex < textIndex)
            }
        visiblePrompt.contextParts
            .filter { part ->
                includeUnsupportedAttachments ||
                    part !is PromptPart.Resource ||
                    promptLineRange(part.uri) != null ||
                    isTextLikeMimeType(part.mimeType.orEmpty())
            }
            .forEach { mergeContextPart(it) }
        attachmentThumbnails.clear()
    }

    fun putTextAfterContext() {
        contextBeforeText = parts.isNotEmpty()
    }

    fun restoreTextOrder(textFollowsContext: Boolean) {
        contextBeforeText = textFollowsContext && parts.isNotEmpty()
    }

    private fun isAttachment(part: PromptPart): Boolean = when (part) {
        is PromptPart.Image -> true
        is PromptPart.ResourceLink -> false
        is PromptPart.Resource -> promptLineRange(part.uri) == null
        is PromptPart.Text -> false
    }

    private fun isFileReference(part: PromptPart): Boolean = when (part) {
        is PromptPart.ResourceLink -> true
        is PromptPart.Resource -> promptLineRange(part.uri) != null
        is PromptPart.Text, is PromptPart.Image -> false
    }

    private fun partFileReference(part: PromptPart): FileReference? = when {
        !isFileReference(part) -> null
        part is PromptPart.ResourceLink -> part.toFileReference()
        part is PromptPart.Resource -> part.toFileReference()
        else -> null
    }

    private fun partPath(part: PromptPart): String? = when (part) {
        is PromptPart.ResourceLink -> promptUriToPath(part.uri)
        is PromptPart.Resource -> promptUriToPath(part.uri)
        is PromptPart.Image -> part.path
        is PromptPart.Text -> null
    }

    private fun attachmentPath(part: PromptPart): String? = when (part) {
        is PromptPart.Image -> part.path

        is PromptPart.Resource -> promptUriToPath(part.uri)
            .takeIf { promptLineRange(part.uri) == null }

        is PromptPart.ResourceLink, is PromptPart.Text -> null
    }

    private fun sameContextSlot(a: PromptPart, b: PromptPart): Boolean = when {
        a is PromptPart.Image && b is PromptPart.Image ->
            if (a.path != null || b.path != null) {
                a.path == b.path
            } else {
                a.name == b.name && a.mimeType == b.mimeType
            }

        a is PromptPart.Resource && b is PromptPart.Resource ->
            promptUriToPath(a.uri) == promptUriToPath(b.uri) &&
                promptLineRange(a.uri) == promptLineRange(b.uri)

        a is PromptPart.ResourceLink && b is PromptPart.ResourceLink ->
            promptUriToPath(a.uri) == promptUriToPath(b.uri) &&
                promptLineRange(a.uri) == promptLineRange(b.uri)

        a is PromptPart.Resource && b is PromptPart.ResourceLink ->
            promptUriToPath(a.uri) == promptUriToPath(b.uri) &&
                promptLineRange(a.uri) == promptLineRange(b.uri)

        a is PromptPart.ResourceLink && b is PromptPart.Resource ->
            promptUriToPath(a.uri) == promptUriToPath(b.uri) &&
                promptLineRange(a.uri) == promptLineRange(b.uri)

        else -> false
    }

    private fun contextSlotPriority(part: PromptPart): Int = when (part) {
        is PromptPart.Resource.Text -> 3
        is PromptPart.Resource.Blob -> 2
        is PromptPart.ResourceLink -> 1
        is PromptPart.Image -> 0
        is PromptPart.Text -> 0
    }

    private fun readFileReferenceContent(fileRef: FileReference): String? {
        if (!fileRef.hasLineRange) return "@${fileRef.path}"
        return try {
            val file = File(fileRef.path)
            if (!file.exists() || !file.isFile) return null
            val lines = file.readLines()
            if (lines.isEmpty()) return null
            val startIdx = (fileRef.startLine - 1).coerceIn(0, lines.size - 1)
            val endIdx = (fileRef.endLine - 1).coerceIn(startIdx, lines.size - 1)
            val selectedLines = lines.subList(startIdx, endIdx + 1)
            val totalLines = selectedLines.size
            if (totalLines <= CODE_PREVIEW_THRESHOLD_LINES) {
                val lineNumbers = (fileRef.startLine..fileRef.endLine).toList()
                val formatted = selectedLines.zip(lineNumbers).joinToString("\n") { (line, num) ->
                    "%4d | %s".format(num, line)
                }
                "```file:${fileRef.path} lines:${fileRef.startLine}-${fileRef.endLine}\n$formatted\n```"
            } else {
                "```file:${fileRef.path} lines:${fileRef.startLine}-${fileRef.endLine} ($totalLines lines)\n```"
            }
        } catch (error: Exception) {
            promptDraftLog.warn(
                "Failed to read file reference: ${fileNameFromPath(fileRef.path)}",
                error,
            )
            null
        }
    }

    companion object {
        fun of(text: String): PromptDraft = PromptDraft().apply { this.text = text }

        /** Snapshots a typed body plus context parts into a sendable prompt. */
        fun promptOf(text: String, parts: List<PromptPart>, expandedTextSnapshot: String?): Prompt =
            PromptDraft().apply {
                this.text = text
                this.parts.addAll(parts)
            }.snapshot(expandedTextSnapshot = expandedTextSnapshot)
    }
}

internal fun PromptPart.promptPath(): String? = when (this) {
    is PromptPart.Image -> path
    is PromptPart.ResourceLink -> promptUriToPath(uri)
    is PromptPart.Resource -> promptUriToPath(uri)
    is PromptPart.Text -> null
}

internal fun PromptPart.promptName(): String? = when (this) {
    is PromptPart.Image -> name
    is PromptPart.ResourceLink -> name
    is PromptPart.Resource -> name ?: fileNameFromPath(promptUriToPath(uri))
    is PromptPart.Text -> null
}

internal fun PromptPart.promptMimeType(): String? = when (this) {
    is PromptPart.Image -> mimeType
    is PromptPart.ResourceLink -> null
    is PromptPart.Resource -> mimeType
    is PromptPart.Text -> null
}

internal fun Prompt.toFileReferences(): List<FileReference> = parts.mapNotNull { part ->
    when (part) {
        is PromptPart.ResourceLink -> part.toFileReference()
        is PromptPart.Resource -> part.takeIf { promptLineRange(it.uri) != null }?.toFileReference()
        is PromptPart.Text, is PromptPart.Image -> null
    }
}

private fun PromptPart.ResourceLink.toFileReference(): FileReference {
    val range = promptLineRange(uri)
    return FileReference(
        path = promptUriToPath(uri),
        startLine = range?.first ?: 0,
        endLine = range?.last ?: 0,
    )
}

private fun PromptPart.Resource.toFileReference(): FileReference {
    val range = promptLineRange(uri)
    return FileReference(
        path = promptUriToPath(uri),
        startLine = range?.first ?: 0,
        endLine = range?.last ?: 0,
        selectedText = (this as? PromptPart.Resource.Text)?.text,
    )
}

private fun promptFileName(path: String): String = fileNameFromPath(path).ifBlank { "file" }

private fun stripAtPathRefs(text: String, referencePaths: Collection<String>): String {
    if (referencePaths.isEmpty() || !text.contains('@')) return text.trim()
    return referencePaths.fold(text) { result, path ->
        val atPath = "@$path"
        if (result.contains(atPath)) result.replace(atPath, "").trim() else result
    }.trim()
}
