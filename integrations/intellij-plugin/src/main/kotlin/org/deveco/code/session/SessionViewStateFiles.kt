package org.deveco.code.session

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.intellij.openapi.project.Project
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.deveco.code.session.panel.PanelState
import org.deveco.code.session.panel.PanelTabType
import org.deveco.code.util.PluginStateFiles
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.stream.Collectors

internal data class PersistedFileReference(
    var path: String? = null,
    var startLine: Int? = null,
    var endLine: Int? = null,
)

internal data class PersistedAttachment(
    var name: String? = null,
    var path: String? = null,
    var mimeType: String? = null,
    var isImage: Boolean? = null,
)

internal data class PersistedPromptPart(
    var type: String? = null,
    var text: String? = null,
    var path: String? = null,
    var uri: String? = null,
    var name: String? = null,
    var mimeType: String? = null,
    var audience: String? = null,
)

/** Serialized projection of the UI-only fields owned by [SessionViewState]. */
internal data class PersistedView(
    var promptBookmarks: MutableList<String>? = null,
    var viewedTurnIds: MutableList<String>? = null,
    var findQuery: String? = null,
    var draft: String? = null,
    var promptParts: MutableList<PersistedPromptPart>? = null,
    var textFollowsContext: Boolean? = null,
    var selectedEffortId: String? = null,
    var permissionModeId: String? = null,
    var fileReferences: MutableList<PersistedFileReference>? = null,
    var attachments: MutableList<PersistedAttachment>? = null,
    var anchorMessageId: String? = null,
    var firstVisibleItemIndex: Int? = null,
    var firstVisibleItemOffset: Int? = null,
    var followTail: Boolean? = null,
    var expandedThoughts: MutableMap<String, Boolean>? = null,
    var expandedTools: MutableMap<String, Boolean>? = null,
    var previewFilePath: String? = null,
    var previewLine: Int? = null,
    var previewOffset: Int? = null,
    var previewLimit: Int? = null,
    var previewProportion: Float? = null,
    var panel: PanelState? = null,
)

internal data class SessionViewFile(
    var schemaVersion: Int? = null,
    var sessionId: String? = null,
    var savedAt: Long? = null,
    var view: PersistedView? = null,
)

internal data class IndexedSession(
    var file: String? = null,
    var lastAccessedAt: Long = 0,
    var hasUserInput: Boolean = false,
)

internal data class SessionViewIndex(
    var schemaVersion: Int? = null,
    var sessions: MutableMap<String, IndexedSession>? = null,
    var sideChatOwners: MutableMap<String, String>? = null,
)

internal data class IndexReadResult(
    val exists: Boolean,
    val index: SessionViewIndex?,
    val bytes: Long,
    val error: Throwable?,
) {
    val missing: Boolean get() = !exists
    val corrupt: Boolean get() = exists && index == null
}

internal data class SessionFileReadResult(
    val exists: Boolean,
    val file: SessionViewFile?,
    val bytes: Long,
    val error: Throwable?,
) {
    val missing: Boolean get() = !exists
    val corrupt: Boolean get() = exists && file == null
}

internal object SessionViewStateLimits {
    const val MAX_SESSION_FILES = 200
    const val MAX_TOTAL_BYTES = 8L * 1024 * 1024
    const val MAX_CACHED_STATES = 16
    const val MAX_VIEWED_TURNS = 500
    const val FLUSH_DELAY_MS = 400L
    const val MAX_DRAFT_CHARS = 64 * 1024
    const val MAX_PROMPT_PARTS = 30
    const val MAX_EXPANDED_IDS = 300
}

/**
 * File layout and persistence for session view state. This object owns neither
 * the project service nor any cache; callers decide when to load.
 */
internal object SessionViewStateFiles {
    const val SCHEMA_VERSION = 2
    const val INDEX_FILE = "session-view-state/index.json"
    const val SESSIONS_DIR = "session-view-state/sessions"

    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()

    fun indexFile(project: Project): Path = PluginStateFiles.path(project, INDEX_FILE)

    fun sessionsDir(project: Project): Path = PluginStateFiles.path(project, SESSIONS_DIR)

    fun sessionFile(project: Project, sessionId: String): Path =
        PluginStateFiles.path(project, "$SESSIONS_DIR/${sessionFileName(sessionId)}")

    fun sessionFileName(sessionId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sessionId.toByteArray(StandardCharsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            digest.forEach { byte ->
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 0x0f])
            }
        }
        return "$hex.json"
    }

    fun readIndex(project: Project): IndexReadResult {
        val path = indexFile(project)
        if (!Files.isRegularFile(path)) {
            return IndexReadResult(exists = false, index = null, bytes = 0, error = null)
        }
        val bytes = runCatching { Files.size(path) }.getOrDefault(0)
        return runCatching {
            val parsed = gson.fromJson(
                Files.readString(path, StandardCharsets.UTF_8),
                SessionViewIndex::class.java,
            ) ?: error("empty index")
            require(parsed.schemaVersion == SCHEMA_VERSION) {
                "unsupported schemaVersion=${parsed.schemaVersion}"
            }
            require(parsed.sessions != null) { "missing sessions" }
            IndexReadResult(exists = true, index = parsed.normalized(), bytes = bytes, error = null)
        }.getOrElse { error ->
            IndexReadResult(exists = true, index = null, bytes = bytes, error = error)
        }
    }

    fun writeIndex(project: Project, index: SessionViewIndex) {
        PluginStateFiles.writeJson(project, INDEX_FILE, index.normalized())
    }

    fun readSession(project: Project, sessionId: String): SessionFileReadResult {
        val result = readSessionFile(sessionFile(project, sessionId))
        val file = result.file ?: return result
        if (file.sessionId != sessionId) {
            return SessionFileReadResult(
                exists = true,
                file = null,
                bytes = result.bytes,
                error = IllegalStateException(
                    "session file id=${file.sessionId} does not match id=$sessionId",
                ),
            )
        }
        return result
    }

    fun readSessionFile(path: Path): SessionFileReadResult {
        if (!Files.isRegularFile(path)) {
            return SessionFileReadResult(exists = false, file = null, bytes = 0, error = null)
        }
        val bytes = runCatching { Files.size(path) }.getOrDefault(0)
        return runCatching {
            val parsed = gson.fromJson(
                Files.readString(path, StandardCharsets.UTF_8),
                SessionViewFile::class.java,
            ) ?: error("empty session view file")
            require(parsed.schemaVersion == null || parsed.schemaVersion == SCHEMA_VERSION) {
                "unsupported schemaVersion=${parsed.schemaVersion}"
            }
            val view = parsed.view ?: error("missing view")
            require(!parsed.sessionId.isNullOrBlank()) { "missing sessionId" }
            SessionFileReadResult(
                exists = true,
                file = parsed.copy(view = view.normalized()),
                bytes = bytes,
                error = null,
            )
        }.getOrElse { error ->
            SessionFileReadResult(exists = true, file = null, bytes = bytes, error = error)
        }
    }

    fun writeSession(project: Project, sessionId: String, savedAt: Long, view: PersistedView) {
        PluginStateFiles.writeJson(
            project,
            "$SESSIONS_DIR/${sessionFileName(sessionId)}",
            SessionViewFile(
                schemaVersion = SCHEMA_VERSION,
                sessionId = sessionId,
                savedAt = savedAt,
                view = view.normalized(),
            ),
        )
    }

    fun deleteSession(project: Project, sessionId: String): Boolean =
        runCatching { Files.deleteIfExists(sessionFile(project, sessionId)) }.getOrDefault(false)

    fun deleteIndex(project: Project): Boolean =
        runCatching { Files.deleteIfExists(indexFile(project)) }.getOrDefault(false)

    fun listSessionFiles(project: Project): List<Path> {
        val dir = sessionsDir(project)
        if (!Files.isDirectory(dir)) return emptyList()
        return runCatching {
            Files.list(dir).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                    .sorted()
                    .collect(Collectors.toList())
            }
        }.getOrDefault(emptyList())
    }

    fun quarantine(path: Path): Path? = runCatching {
        val target = path.resolveSibling("${path.fileName}.corrupt-${System.currentTimeMillis()}")
        Files.move(path, target, StandardCopyOption.REPLACE_EXISTING)
        target
    }.getOrNull()

    fun fileSize(path: Path): Long = runCatching { Files.size(path) }.getOrDefault(0)

    private fun SessionViewIndex.normalized(): SessionViewIndex {
        val normalizedSessions = sessions.orEmpty().entries.mapNotNull { (sessionId, entry) ->
            if (sessionId.isBlank()) return@mapNotNull null
            sessionId to IndexedSession(
                file = sessionFileName(sessionId),
                lastAccessedAt = entry?.lastAccessedAt ?: 0,
                hasUserInput = entry?.hasUserInput == true,
            )
        }.toMap(LinkedHashMap())
        val normalizedOwners = sideChatOwners.orEmpty()
            .filterKeys { it.isNotBlank() }
            .filterValues { it.isNotBlank() }
            .toMap(LinkedHashMap())
        return SessionViewIndex(
            schemaVersion = SCHEMA_VERSION,
            sessions = normalizedSessions,
            sideChatOwners = normalizedOwners,
        )
    }

    private val HEX = "0123456789abcdef".toCharArray()
}

internal fun PersistedView.normalized(): PersistedView = copy(
    promptBookmarks = promptBookmarks?.takeIf { it.isNotEmpty() },
    viewedTurnIds = viewedTurnIds
        ?.takeLast(SessionViewStateLimits.MAX_VIEWED_TURNS)
        ?.toMutableList()
        ?.takeIf { it.isNotEmpty() },
    findQuery = findQuery?.takeIf { it.isNotEmpty() },
    draft = draft
        ?.take(SessionViewStateLimits.MAX_DRAFT_CHARS)
        ?.takeIf { it.isNotEmpty() },
    selectedEffortId = selectedEffortId?.takeIf { it.isNotBlank() },
    permissionModeId = permissionModeId?.takeIf { it.isNotBlank() },
    promptParts = promptParts
        ?.takeLast(SessionViewStateLimits.MAX_PROMPT_PARTS)
        ?.toMutableList()
        ?.takeIf { it.isNotEmpty() },
    textFollowsContext = textFollowsContext?.takeIf { it },
    fileReferences = fileReferences?.takeIf { it.isNotEmpty() },
    attachments = attachments?.takeIf { it.isNotEmpty() },
    firstVisibleItemIndex = firstVisibleItemIndex?.takeIf { it != 0 },
    firstVisibleItemOffset = firstVisibleItemOffset?.takeIf { it != 0 },
    followTail = followTail?.takeUnless { it },
    expandedThoughts = expandedThoughts?.entries
        ?.toList()
        ?.takeLast(SessionViewStateLimits.MAX_EXPANDED_IDS)
        ?.associate { it.key to it.value }
        ?.toMap(LinkedHashMap())
        ?.takeIf { it.isNotEmpty() },
    expandedTools = expandedTools?.entries
        ?.toList()
        ?.takeLast(SessionViewStateLimits.MAX_EXPANDED_IDS)
        ?.associate { it.key to it.value }
        ?.toMap(LinkedHashMap())
        ?.takeIf { it.isNotEmpty() },
    previewProportion = previewProportion?.takeIf { it != 0f },
    panel = panel?.takeUnless { it == PanelState() },
)

internal fun PersistedView.hasUserInput(): Boolean = !draft.isNullOrEmpty() ||
    !promptParts.isNullOrEmpty() ||
    !fileReferences.isNullOrEmpty() ||
    !attachments.isNullOrEmpty() ||
    !selectedEffortId.isNullOrBlank() ||
    !permissionModeId.isNullOrBlank()

internal fun PersistedView.isEffectivelyEmpty(): Boolean = normalized() == PersistedView()

internal fun PersistedView.sideChatSessionIds(): Set<String> {
    val panel = panel ?: return emptySet()
    val tabStates = panel.tabStates.orEmpty()
    return panel.tabs.orEmpty()
        .asSequence()
        .filter { tab -> tab.type == PanelTabType.SIDE_CHAT }
        .mapNotNull { tab -> tabStates[tab.id]?.sideChatSessionId?.takeIf { it.isNotBlank() } }
        .toSet()
}

internal fun SessionViewState.toPersistedView(): PersistedView = PersistedView(
    promptBookmarks = promptBookmarks.toList().takeIf { it.isNotEmpty() }?.toMutableList(),
    viewedTurnIds = viewedTurnIds
        .toList()
        .takeLast(SessionViewStateLimits.MAX_VIEWED_TURNS)
        .takeIf { it.isNotEmpty() }
        ?.toMutableList(),
    findQuery = findQuery.takeIf { it.isNotEmpty() },
    draft = draft
        .take(SessionViewStateLimits.MAX_DRAFT_CHARS)
        .takeIf { it.isNotEmpty() },
    selectedEffortId = selectedEffortId?.takeIf { it.isNotBlank() },
    permissionModeId = permissionModeId?.takeIf { it.isNotBlank() },
    promptParts = promptParts
        .takeLast(SessionViewStateLimits.MAX_PROMPT_PARTS)
        .mapNotNull { part -> part.toPersistedPromptPart() }
        .takeIf { it.isNotEmpty() }
        ?.toMutableList(),
    textFollowsContext = textFollowsContext.takeIf { it },
    anchorMessageId = anchorMessageId,
    firstVisibleItemIndex = firstVisibleItemIndex.takeIf { it != 0 },
    firstVisibleItemOffset = firstVisibleItemOffset.takeIf { it != 0 },
    followTail = followTail.takeUnless { it },
    expandedThoughts = expandedThoughts.entries
        .toList()
        .takeLast(SessionViewStateLimits.MAX_EXPANDED_IDS)
        .associate { (key, value) -> key to value }
        .takeIf { it.isNotEmpty() }
        ?.toMutableMap(),
    expandedTools = expandedTools.entries
        .toList()
        .takeLast(SessionViewStateLimits.MAX_EXPANDED_IDS)
        .associate { (key, value) -> key to value }
        .takeIf { it.isNotEmpty() }
        ?.toMutableMap(),
    previewFilePath = previewFilePath,
    previewLine = previewLine,
    previewOffset = previewOffset,
    previewLimit = previewLimit,
    previewProportion = previewProportion.takeIf { it != 0f },
    panel = panel?.takeUnless { it == PanelState() },
).normalized()

private fun PromptPart.toPersistedPromptPart(): PersistedPromptPart? = when (this) {
    is PromptPart.Text -> PersistedPromptPart(
        type = "text",
        text = text.take(SessionViewStateLimits.MAX_DRAFT_CHARS),
        audience = audience.name,
    )

    is PromptPart.Image -> PersistedPromptPart(
        type = "image",
        path = path,
        name = name,
        mimeType = mimeType,
    )

    is PromptPart.ResourceLink -> PersistedPromptPart(
        type = "link",
        uri = uri,
        name = name,
    )

    is PromptPart.Resource.Text -> PersistedPromptPart(
        type = "resource-text",
        text = text.take(SessionViewStateLimits.MAX_DRAFT_CHARS),
        uri = uri,
        name = name,
        mimeType = mimeType,
    )

    is PromptPart.Resource.Blob -> PersistedPromptPart(
        type = "resource-blob",
        text = base64Content,
        uri = uri,
        name = name,
        mimeType = mimeType,
    )
}

internal fun PersistedView.toSessionViewState(): SessionViewState = SessionViewState.initial().copy(
    anchorMessageId = anchorMessageId,
    firstVisibleItemIndex = firstVisibleItemIndex ?: 0,
    firstVisibleItemOffset = firstVisibleItemOffset ?: 0,
    followTail = followTail ?: true,
    expandedThoughts = expandedThoughts.orEmpty(),
    expandedTools = expandedTools.orEmpty(),
    previewFilePath = previewFilePath,
    previewLine = previewLine,
    previewOffset = previewOffset,
    previewLimit = previewLimit,
    previewProportion = previewProportion ?: 0f,
    panel = panel?.takeUnless { it == PanelState() },
    draft = draft.orEmpty(),
    promptParts = restoredPromptParts(),
    textFollowsContext = textFollowsContext == true,
    selectedEffortId = selectedEffortId?.takeIf { it.isNotBlank() },
    permissionModeId = permissionModeId?.takeIf { it.isNotBlank() },
    promptBookmarks = promptBookmarks.orEmpty().toSet(),
    viewedTurnIds = viewedTurnIds.orEmpty()
        .takeLast(SessionViewStateLimits.MAX_VIEWED_TURNS)
        .toSet(),
    findQuery = findQuery.orEmpty(),
)

private fun PersistedView.restoredPromptParts(): List<PromptPart> {
    val restored = promptParts.orEmpty().mapNotNull { part ->
        when (part.type) {
            "text" -> PromptPart.Text(part.text.orEmpty())

            "image" -> {
                val path = part.path?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                PromptPart.Image(
                    path = path,
                    name = part.name.orEmpty(),
                    mimeType = part.mimeType.orEmpty(),
                )
            }

            "link" -> {
                val uri = part.uri?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                PromptPart.ResourceLink(uri = uri, name = part.name.orEmpty())
            }

            "resource-text" -> {
                val uri = part.uri?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val text = part.text?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                PromptPart.Resource.Text(
                    uri = uri,
                    text = text,
                    name = part.name,
                    mimeType = part.mimeType?.takeIf { it.isNotBlank() } ?: "text/plain",
                )
            }

            "resource-blob" -> {
                val uri = part.uri?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val content = part.text?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                PromptPart.Resource.Blob(
                    uri = uri,
                    name = part.name,
                    mimeType = part.mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream",
                    base64Content = content,
                )
            }

            else -> null
        }
    }
    if (restored.isNotEmpty()) return restored

    // Upgrade state written before the prompt model migration.
    val references = fileReferences.orEmpty().mapNotNull { reference ->
        val path = reference.path?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val start = reference.startLine ?: 0
        val end = reference.endLine ?: start
        val range = if (start > 0 && end >= start) start..end else null
        PromptPart.ResourceLink(
            uri = pathToPromptUri(path, range),
            name = path.substringAfterLast('/').substringAfterLast('\\'),
        )
    }
    val legacyAttachments = attachments.orEmpty().mapNotNull { attachment ->
        val name = attachment.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val path = attachment.path?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        if (attachment.isImage == true) {
            PromptPart.Image(path = path, name = name, mimeType = attachment.mimeType.orEmpty())
        } else {
            PromptPart.ResourceLink(uri = pathToPromptUri(path), name = name)
        }
    }
    return references + legacyAttachments
}
