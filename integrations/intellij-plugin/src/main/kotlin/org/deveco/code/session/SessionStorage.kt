package org.deveco.code.session

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.SessionInfo
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.session.ledger.FileChangeLedger
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.deveco.code.session.model.prompt.promptMimeType
import org.deveco.code.session.model.prompt.promptName
import org.deveco.code.session.model.prompt.promptPath
import org.deveco.code.session.model.prompt.promptUriToPath
import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.panel.ChangeEvidence
import org.deveco.code.session.panel.ChangeEvidenceBasis
import org.deveco.code.session.panel.ChangeEvidenceConfidence
import org.deveco.code.session.panel.ChangeEvidenceSource
import org.deveco.code.session.panel.ChangeStatus
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.panel.normalizedChangeEvidence
import org.deveco.code.util.PluginStateFiles
import java.util.Base64

private val log = Logger.getInstance("SessionStorage")

data class FavoriteRecord(
    val sessionId: String,
    val updatedAt: String?,
    val title: String?,
    val archivedAt: Long? = null,
)

enum class SessionSortMode { RECENT, MANUAL }

object SessionStorage {
    // Keep the legacy key so sessions favorited by earlier plugin versions
    // remain pinned after the UI terminology changed.
    private const val PINNED_KEY = "deveco.sessions.favorites"
    private const val ARCHIVED_KEY = "deveco.sessions.archived"
    private const val NEW_SESSION_KEY = "deveco.sessions.new"
    private const val INTERACTED_KEY = "deveco.sessions.interacted"
    private const val ABNORMAL_KEY = "deveco.sessions.abnormal"
    private const val UNREAD_KEY = "deveco.sessions.unread"
    private const val TITLE_KEY = "deveco.sessions.titles"
    private const val LAST_ACTIVE_KEY = "deveco.sessions.lastActive"
    private const val ATTACHMENTS_KEY = "deveco.sessions.attachments"
    private const val FILE_REFS_KEY = "deveco.sessions.filerefs"
    private const val ORIG_TEXT_KEY = "deveco.sessions.origtext"
    private const val BACKEND_MSG_COUNT_KEY = "deveco.sessions.backendmsgcount"
    private const val INTERRUPTED_KEY = "deveco.sessions.interrupted"
    private const val PINNED_SORT_KEY = "deveco.sessions.pinnedSort"
    private const val PINNED_ORDER_KEY = "deveco.sessions.pinnedOrder"
    private const val RECENT_SORT_KEY = "deveco.sessions.recentSort"
    private const val RECENT_ORDER_KEY = "deveco.sessions.recentOrder"
    private const val ITEM_SEP = "\n"
    private const val FIELD_SEP = "\t"
    private const val STATE_FILE = "sessions.properties"
    private const val DURATION_FILE = "durations.properties"
    private const val TURN_CHANGES_FILE_PREFIX = "turn-changes-"
    private val turnChangesType = object : TypeToken<List<StoredTurnChanges>>() {}.type

    /**
     * Legacy conversations are the only ones allowed to have plugin-side prompt
     * decorations. Any previously written key opts the session into that adapter;
     * new sessions never create these keys.
     */
    fun isLegacyConversation(project: Project, sessionId: String): Boolean = listOf(
        ATTACHMENTS_KEY,
        FILE_REFS_KEY,
        ORIG_TEXT_KEY,
        BACKEND_MSG_COUNT_KEY,
        INTERRUPTED_KEY,
    ).any { key -> value(project, "$key.$sessionId") != null }

    fun lastActiveSessionId(project: Project): String? = value(project, LAST_ACTIVE_KEY)?.takeIf { it.isNotBlank() }

    fun pinnedSortMode(project: Project): SessionSortMode = sortMode(project, PINNED_SORT_KEY)

    fun setPinnedSortMode(project: Project, mode: SessionSortMode) = setSortMode(project, PINNED_SORT_KEY, mode)

    fun pinnedOrder(project: Project): List<String> = sortOrder(project, PINNED_ORDER_KEY)

    fun setPinnedOrder(project: Project, sessionIds: List<String>) = setSortOrder(project, PINNED_ORDER_KEY, sessionIds)

    fun recentSortMode(project: Project): SessionSortMode = sortMode(project, RECENT_SORT_KEY)

    fun setRecentSortMode(project: Project, mode: SessionSortMode) = setSortMode(project, RECENT_SORT_KEY, mode)

    fun recentOrder(project: Project): List<String> = sortOrder(project, RECENT_ORDER_KEY)

    fun setRecentOrder(project: Project, sessionIds: List<String>) = setSortOrder(project, RECENT_ORDER_KEY, sessionIds)

    fun setLastActiveSessionId(project: Project, sessionId: String?) {
        putValue(project, LAST_ACTIVE_KEY, sessionId?.takeIf { it.isNotBlank() })
    }

    private fun sortMode(project: Project, key: String): SessionSortMode = when (value(project, key)) {
        "manual" -> SessionSortMode.MANUAL
        else -> SessionSortMode.RECENT
    }

    private fun setSortMode(project: Project, key: String, mode: SessionSortMode) {
        putValue(project, key, if (mode == SessionSortMode.MANUAL) "manual" else "recent")
    }

    private fun sortOrder(project: Project, key: String): List<String> = value(project, key)
        .orEmpty()
        .split(ITEM_SEP)
        .filter { it.isNotBlank() }

    private fun setSortOrder(project: Project, key: String, sessionIds: List<String>) {
        val ids = sessionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        putValue(project, key, ids.takeIf { it.isNotEmpty() }?.joinToString(ITEM_SEP))
    }

    @OptIn(UnstableApi::class)
    fun togglePinned(project: Project, info: SessionInfo, pinned: Boolean? = null) {
        val map = readMap(project, PINNED_KEY).toMutableMap()
        val id = info.sessionId.value
        val shouldAdd = pinned ?: (id !in map)
        if (shouldAdd) map[id] = FavoriteRecord(id, info.updatedAt, info.title) else map.remove(id)
        writeMap(project, PINNED_KEY, map)
    }

    fun removePinned(project: Project, sessionId: String) {
        val map = readMap(project, PINNED_KEY).toMutableMap()
        if (map.remove(sessionId) != null) writeMap(project, PINNED_KEY, map)
    }

    fun pinnedIds(project: Project): Set<String> = readMap(project, PINNED_KEY).keys

    @OptIn(UnstableApi::class)
    fun archive(project: Project, info: SessionInfo) {
        val map = readMap(project, ARCHIVED_KEY).toMutableMap()
        val id = info.sessionId.value
        map[id] = FavoriteRecord(id, info.updatedAt, info.title, System.currentTimeMillis())
        writeMap(project, ARCHIVED_KEY, map)
    }

    @OptIn(UnstableApi::class)
    fun archiveBatch(project: Project, infos: List<SessionInfo>) {
        if (infos.isEmpty()) return
        val map = readMap(project, ARCHIVED_KEY).toMutableMap()
        val archivedAt = System.currentTimeMillis()
        infos.forEach { info ->
            val id = info.sessionId.value
            map[id] = FavoriteRecord(id, info.updatedAt, info.title, archivedAt)
        }
        writeMap(project, ARCHIVED_KEY, map)
    }

    fun unarchive(project: Project, sessionId: String) {
        val map = readMap(project, ARCHIVED_KEY).toMutableMap()
        if (map.remove(sessionId) != null) writeMap(project, ARCHIVED_KEY, map)
    }

    fun archived(project: Project): Map<String, FavoriteRecord> = readMap(project, ARCHIVED_KEY)

    fun archivedIds(project: Project): Set<String> = readMap(project, ARCHIVED_KEY).keys

    fun setCustomTitle(project: Project, sessionId: String, title: String) {
        val map = readTitleMap(project).toMutableMap()
        val trimmed = title.trim()
        if (trimmed.isEmpty()) map.remove(sessionId) else map[sessionId] = trimmed
        writeTitleMap(project, map)
    }

    fun customTitle(project: Project, sessionId: String): String? = readTitleMap(project)[sessionId]

    fun customTitles(project: Project): Map<String, String> = readTitleMap(project)

    fun removeCustomTitle(project: Project, sessionId: String) {
        val map = readTitleMap(project).toMutableMap()
        if (map.remove(sessionId) != null) writeTitleMap(project, map)
    }

    fun addNewSession(project: Project, sessionId: String) {
        val ids = newSessionIds(project).toMutableSet()
        if (ids.add(sessionId)) persistNewSessionIds(project, ids)
    }

    fun removeNewSession(project: Project, sessionId: String) {
        val ids = newSessionIds(project)
        if (sessionId in ids) persistNewSessionIds(project, ids - sessionId)
    }

    fun newSessionIds(project: Project): Set<String> {
        val raw = value(project, NEW_SESSION_KEY).orEmpty()
        return if (raw.isBlank()) emptySet() else raw.split(ITEM_SEP).filter { it.isNotBlank() }.toSet()
    }

    fun rebuildNewSessionIds(project: Project, liveIds: Set<String>) {
        val interacted = interactedIds(project)
        val hasDuration = loadLastDurations(project).keys
        val existingNew = newSessionIds(project)
        val notYetInBackend = existingNew - interacted - hasDuration - liveIds
        persistNewSessionIds(project, (liveIds - interacted - hasDuration) + notYetInBackend)
    }

    fun interactedIds(project: Project): Set<String> {
        val raw = value(project, INTERACTED_KEY).orEmpty()
        return if (raw.isBlank()) emptySet() else raw.split(ITEM_SEP).filter { it.isNotBlank() }.toSet()
    }

    fun markInteracted(project: Project, sessionId: String) {
        val ids = interactedIds(project).toMutableSet()
        if (ids.add(sessionId)) persistInteractedIds(project, ids)
        removeNewSession(project, sessionId)
    }

    fun markInteractedBatch(project: Project, sessionIds: Set<String>) {
        if (sessionIds.isEmpty()) return
        val ids = interactedIds(project).toMutableSet()
        if (ids.addAll(sessionIds)) persistInteractedIds(project, ids)
    }

    fun pruneInteractedIds(project: Project, liveIds: Set<String>) {
        val ids = interactedIds(project)
        val pruned = ids.filter { it in liveIds }
        if (pruned.size != ids.size) persistInteractedIds(project, pruned.toSet())
    }

    private fun persistNewSessionIds(project: Project, ids: Set<String>) {
        putValue(project, NEW_SESSION_KEY, ids.takeIf { it.isNotEmpty() }?.joinToString(ITEM_SEP))
    }

    fun abnormalIds(project: Project): Set<String> = readSet(project, ABNORMAL_KEY)

    fun markAbnormal(project: Project, sessionId: String) {
        val ids = abnormalIds(project).toMutableSet()
        if (ids.add(sessionId)) persistSet(project, ABNORMAL_KEY, ids)
    }

    fun clearAbnormal(project: Project, sessionId: String) {
        val ids = abnormalIds(project).toMutableSet()
        if (ids.remove(sessionId)) persistSet(project, ABNORMAL_KEY, ids)
    }

    fun pruneAbnormalIds(project: Project, liveIds: Set<String>) = pruneSet(project, ABNORMAL_KEY, liveIds)

    fun unreadIds(project: Project): Set<String> = readSet(project, UNREAD_KEY)

    fun markUnread(project: Project, sessionId: String) {
        val ids = unreadIds(project).toMutableSet()
        if (ids.add(sessionId)) persistSet(project, UNREAD_KEY, ids)
    }

    fun markRead(project: Project, sessionId: String) {
        val ids = unreadIds(project)
        if (sessionId in ids) persistSet(project, UNREAD_KEY, ids - sessionId)
    }

    fun markReadBatch(project: Project, sessionIds: Set<String>) {
        if (sessionIds.isEmpty()) return
        val ids = unreadIds(project)
        val pruned = ids - sessionIds
        if (pruned.size != ids.size) persistSet(project, UNREAD_KEY, pruned)
    }

    fun pruneUnreadIds(project: Project, liveIds: Set<String>) = pruneSet(project, UNREAD_KEY, liveIds)

    private fun readSet(project: Project, key: String): Set<String> {
        val raw = value(project, key).orEmpty()
        return if (raw.isBlank()) emptySet() else raw.split(ITEM_SEP).filter { it.isNotBlank() }.toSet()
    }

    private fun persistSet(project: Project, key: String, ids: Set<String>) {
        putValue(project, key, ids.takeIf { it.isNotEmpty() }?.joinToString(ITEM_SEP))
    }

    private fun pruneSet(project: Project, key: String, liveIds: Set<String>) {
        val ids = readSet(project, key)
        val pruned = ids.filter { it in liveIds }
        if (pruned.size != ids.size) persistSet(project, key, pruned.toSet())
    }

    private fun persistInteractedIds(project: Project, ids: Set<String>) {
        putValue(project, INTERACTED_KEY, ids.takeIf { it.isNotEmpty() }?.joinToString(ITEM_SEP))
    }

    fun saveLastDuration(project: Project, sessionId: String, duration: Long) {
        val props = runCatching { PluginStateFiles.readProperties(project, DURATION_FILE) }
            .onFailure { log.warn("Failed to load durations", it) }
            .getOrDefault(java.util.Properties())
        props.setProperty(sessionId, duration.toString())
        runCatching { PluginStateFiles.writeProperties(project, DURATION_FILE, props) }
            .onFailure { log.warn("Failed to save durations", it) }
    }

    fun removeLastDuration(project: Project, sessionId: String) {
        val props = runCatching { PluginStateFiles.readProperties(project, DURATION_FILE) }
            .getOrDefault(java.util.Properties())
        if (props.remove(sessionId) != null) {
            runCatching { PluginStateFiles.writeProperties(project, DURATION_FILE, props) }
                .onFailure { log.warn("Failed to save durations", it) }
        }
    }

    /**
     * Legacy ordinal-keyed attachment persistence. Values are converted back into
     * PromptPart.Image / PromptPart.ResourceLink before entering conversation state.
     * Each attachment is stored as a line: index|name|path|mimeType|isImage
     */
    internal fun saveAttachments(project: Project, sessionId: String, attachmentsByIndex: Map<Int, List<PromptPart>>) {
        if (attachmentsByIndex.isEmpty()) {
            putValue(project, "$ATTACHMENTS_KEY.$sessionId", null)
            return
        }
        val lines = mutableListOf<String>()
        for ((idx, items) in attachmentsByIndex) {
            for (part in items) {
                val name = part.promptName() ?: continue
                val path = part.promptPath() ?: continue
                val mimeType = part.promptMimeType().orEmpty()
                val safeName = name.replace("%", "%25").replace("|", "%7C")
                val safePath = path.replace("%", "%25").replace("|", "%7C")
                lines.add("$idx|$safeName|$safePath|$mimeType|${part is PromptPart.Image}")
            }
        }
        putValue(project, "$ATTACHMENTS_KEY.$sessionId", lines.joinToString("\n"))
    }

    internal fun loadAttachmentsByIndex(project: Project, sessionId: String): Map<Int, List<PromptPart>> {
        val raw = value(project, "$ATTACHMENTS_KEY.$sessionId").orEmpty()
        if (raw.isBlank()) return emptyMap()
        val result = mutableMapOf<Int, MutableList<PromptPart>>()
        for (line in raw.split("\n").filter { it.isNotBlank() }) {
            val parts = line.split("|")
            if (parts.size < 5) continue
            val idx = parts[0].toIntOrNull() ?: continue
            val name = parts[1].replace("%7C", "|").replace("%25", "%")
            val path = parts[2].replace("%7C", "|").replace("%25", "%")
            val mimeType = parts[3]
            val isImage = parts[4].toBoolean()
            result.getOrPut(idx) {
                mutableListOf()
            }.add(
                if (isImage) {
                    PromptPart.Image(path = path, name = name, mimeType = mimeType)
                } else {
                    PromptPart.ResourceLink(
                        uri = pathToPromptUri(path),
                        name = name,
                    )
                },
            )
        }
        return result.mapValues { it.value.toList() }.toMap()
    }

    internal fun removeAttachments(project: Project, sessionId: String) {
        putValue(project, "$ATTACHMENTS_KEY.$sessionId", null)
    }

    /**
     * Ordinal decoration adapter used to reconstruct typed prompt context for replayed
     * user messages. Each file reference is stored as:
     * index|path|startLine|endLine|base64(selectedText)
     * The final field is omitted when no selected-text snapshot exists.
     */
    internal fun saveFileRefs(project: Project, sessionId: String, fileRefsByIndex: Map<Int, List<FileReference>>) {
        if (fileRefsByIndex.isEmpty()) {
            putValue(project, "$FILE_REFS_KEY.$sessionId", null)
            return
        }
        val lines = mutableListOf<String>()
        for ((idx, refs) in fileRefsByIndex) {
            for (ref in refs) {
                val safePath = ref.path.replace("%", "%25").replace("|", "%7C")
                val selectedText = ref.selectedText
                    ?.let { Base64.getEncoder().encodeToString(it.toByteArray()) }
                val base = "$idx|$safePath|${ref.startLine}|${ref.endLine}"
                lines.add(if (selectedText == null) base else "$base|$selectedText")
            }
        }
        putValue(project, "$FILE_REFS_KEY.$sessionId", lines.joinToString("\n"))
    }

    internal fun loadFileRefsByIndex(project: Project, sessionId: String): Map<Int, List<FileReference>> {
        val raw = value(project, "$FILE_REFS_KEY.$sessionId").orEmpty()
        if (raw.isBlank()) return emptyMap()
        val result = mutableMapOf<Int, MutableList<FileReference>>()
        for (line in raw.split("\n").filter { it.isNotBlank() }) {
            val parts = line.split("|", limit = 5)
            if (parts.size < 4) continue
            val idx = parts[0].toIntOrNull() ?: continue
            val path = parts[1].replace("%7C", "|").replace("%25", "%")
            val startLine = parts[2].toIntOrNull() ?: 0
            val endLine = parts[3].toIntOrNull() ?: 0
            val selectedText = parts.getOrNull(4)
                ?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { String(Base64.getDecoder().decode(it)) }.getOrNull() }
            result.getOrPut(idx) {
                mutableListOf()
            }.add(
                FileReference(
                    path = path,
                    startLine = startLine,
                    endLine = endLine,
                    selectedText = selectedText,
                ),
            )
        }
        return result.mapValues { it.value.toList() }.toMap()
    }

    internal fun removeFileRefs(project: Project, sessionId: String) {
        putValue(project, "$FILE_REFS_KEY.$sessionId", null)
    }

    /**
     * Saves original user message texts, keyed by USER message index (0-based).
     * Used during replay to replace promptText (which includes file content) with the original text.
     * Format: index\toriginalText (tab-separated, index is numeric)
     */
    internal fun saveOriginalTexts(project: Project, sessionId: String, textsByIndex: Map<Int, String>) {
        if (textsByIndex.isEmpty()) {
            putValue(project, "$ORIG_TEXT_KEY.$sessionId", null)
            return
        }
        val lines = textsByIndex.entries.sortedBy { it.key }.map { (idx, text) ->
            "$idx\t${escapeText(text)}"
        }
        putValue(project, "$ORIG_TEXT_KEY.$sessionId", lines.joinToString("\n"))
    }

    internal fun loadOriginalTexts(project: Project, sessionId: String): Map<Int, String> {
        val raw = value(project, "$ORIG_TEXT_KEY.$sessionId").orEmpty()
        if (raw.isBlank()) return emptyMap()
        val result = mutableMapOf<Int, String>()
        for (line in raw.split("\n").filter { it.isNotBlank() }) {
            val tabIdx = line.indexOf("\t")
            if (tabIdx <= 0) continue
            val idx = line.substring(0, tabIdx).toIntOrNull() ?: continue
            val text = unescapeText(line.substring(tabIdx + 1))
            result[idx] = text
        }
        return result.toMap()
    }

    internal fun removeOriginalTexts(project: Project, sessionId: String) {
        putValue(project, "$ORIG_TEXT_KEY.$sessionId", null)
    }

    /**
     * Legacy-only prompt decoration adapter. New sessions keep the prompt itself in ACP and
     * never write these ordinal-keyed keys.
     */
    internal fun persistPromptArtifacts(
        project: Project,
        sessionId: String,
        userMsgIndex: Int,
        originalText: String,
        promptText: String,
        attachments: List<PromptPart>,
        fileReferences: List<FileReference>,
        replayableSlashText: Boolean,
    ) {
        if (!isLegacyConversation(project, sessionId)) return
        val needOriginalText = originalText != promptText ||
            attachments.isNotEmpty() ||
            fileReferences.isNotEmpty() ||
            replayableSlashText
        if (attachments.isNotEmpty() || needOriginalText) {
            val mergedAttachments = loadAttachmentsByIndex(project, sessionId).toMutableMap()
            if (attachments.isNotEmpty()) mergedAttachments[userMsgIndex] = attachments
            saveAttachments(project, sessionId, mergedAttachments)
        }
        if (fileReferences.isNotEmpty() || needOriginalText) {
            val mergedRefs = loadFileRefsByIndex(project, sessionId).toMutableMap()
            if (fileReferences.isNotEmpty()) mergedRefs[userMsgIndex] = fileReferences
            saveFileRefs(project, sessionId, mergedRefs)
        }
        if (needOriginalText) {
            val mergedTexts = loadOriginalTexts(project, sessionId).toMutableMap()
            mergedTexts[userMsgIndex] = originalText
            saveOriginalTexts(project, sessionId, mergedTexts)
        }
    }

    internal fun discardPromptArtifacts(project: Project, sessionId: String, userMsgIndex: Int) {
        if (!isLegacyConversation(project, sessionId)) return
        val attachmentsByIndex = loadAttachmentsByIndex(project, sessionId).toMutableMap()
        if (attachmentsByIndex.remove(userMsgIndex) != null) {
            saveAttachments(project, sessionId, attachmentsByIndex)
        }
        val fileRefsByIndex = loadFileRefsByIndex(project, sessionId).toMutableMap()
        if (fileRefsByIndex.remove(userMsgIndex) != null) {
            saveFileRefs(project, sessionId, fileRefsByIndex)
        }
        val originalTexts = loadOriginalTexts(project, sessionId).toMutableMap()
        if (originalTexts.remove(userMsgIndex) != null) {
            saveOriginalTexts(project, sessionId, originalTexts)
        }
    }

    /**
     * Persistent counter for user messages actually sent to the backend.
     * Used as the save key for fileRefs/attachments/origTexts so it matches
     * the replay index (which only counts backend-replayed messages, not
     * local-only messages like failed prompts or rejected attachments).
     */
    internal fun getBackendUserMsgCount(project: Project, sessionId: String): Int =
        value(project, "$BACKEND_MSG_COUNT_KEY.$sessionId")?.toIntOrNull() ?: 0

    internal fun setBackendUserMsgCount(project: Project, sessionId: String, count: Int) {
        putValue(project, "$BACKEND_MSG_COUNT_KEY.$sessionId", count.toString())
    }

    internal fun legacyUserMsgIndex(project: Project, sessionId: String, skipsReplayIndex: Boolean): Int? =
        if (isLegacyConversation(project, sessionId)) {
            getBackendUserMsgCount(project, sessionId).takeUnless { skipsReplayIndex }
        } else {
            null
        }

    internal fun loadInterruptedIndices(project: Project, sessionId: String): Set<Int> {
        val raw = value(project, "$INTERRUPTED_KEY.$sessionId").orEmpty()
        if (raw.isBlank()) return emptySet()
        return raw.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()
    }

    internal fun saveInterruptedIndices(project: Project, sessionId: String, indices: Set<Int>) {
        if (indices.isEmpty()) {
            putValue(project, "$INTERRUPTED_KEY.$sessionId", null)
        } else {
            putValue(project, "$INTERRUPTED_KEY.$sessionId", indices.joinToString(","))
        }
    }

    internal fun markInterrupted(project: Project, sessionId: String, index: Int) {
        val existing = loadInterruptedIndices(project, sessionId)
        if (index !in existing) {
            saveInterruptedIndices(project, sessionId, existing + index)
        }
    }

    internal fun clearInterrupted(project: Project, sessionId: String, index: Int) {
        val existing = loadInterruptedIndices(project, sessionId)
        if (index in existing) {
            saveInterruptedIndices(project, sessionId, existing - index)
        }
    }

    internal fun saveTurnChanges(project: Project, sessionId: String, changes: Map<Int, TurnChangeSnapshot>) {
        val file = turnChangesFile(sessionId)
        if (changes.isEmpty()) {
            PluginStateFiles.delete(project, file)
            return
        }
        val stored = changes.entries.sortedBy { it.key }.map { (ordinal, snapshot) ->
            StoredTurnChanges(
                ordinal = ordinal,
                fromTools = snapshot.fromTools,
                undone = snapshot.undone,
                changes = snapshot.changes.map { it.toStored() },
            )
        }
        PluginStateFiles.writeJson(project, file, stored)
    }

    internal fun loadTurnChanges(project: Project, sessionId: String): Map<Int, TurnChangeSnapshot> {
        val stored = PluginStateFiles.readJson<List<StoredTurnChanges>>(
            project,
            turnChangesFile(sessionId),
            turnChangesType,
        ).orEmpty()
        return stored.mapNotNull { entry ->
            val ordinal = entry.ordinal ?: return@mapNotNull null
            ordinal to TurnChangeSnapshot(
                changes = entry.changes.orEmpty().mapNotNull { it.toChangeEntry() },
                fromTools = entry.fromTools == true,
                undone = entry.undone == true,
            )
        }.toMap()
    }

    internal fun removeTurnChanges(project: Project, sessionId: String) {
        PluginStateFiles.delete(project, turnChangesFile(sessionId))
    }

    fun deleteLocalSession(project: Project, sessionId: String) {
        if (lastActiveSessionId(project) == sessionId) {
            setLastActiveSessionId(project, null)
        }
        unarchive(project, sessionId)
        removePinned(project, sessionId)
        removeCustomTitle(project, sessionId)
        removeNewSession(project, sessionId)
        removeLastDuration(project, sessionId)
        removeAttachments(project, sessionId)
        removeFileRefs(project, sessionId)
        removeOriginalTexts(project, sessionId)
        removeTurnChanges(project, sessionId)
        FileChangeLedger.deleteSession(project, sessionId)
        putValue(project, "$INTERRUPTED_KEY.$sessionId", null)
        putValue(project, "$BACKEND_MSG_COUNT_KEY.$sessionId", null)
        runCatching { project.getService(SessionModelStore::class.java)?.removeSession(sessionId) }
        runCatching { project.getService(SessionViewStateStore::class.java)?.remove(sessionId) }
        runCatching {
            project.getService(org.deveco.code.session.panel.TerminalRuntimeRegistry::class.java)
                ?.releaseSession(sessionId)
        }
    }

    fun loadLastDurations(project: Project): Map<String, Long> {
        val props = runCatching { PluginStateFiles.readProperties(project, DURATION_FILE) }
            .onFailure { log.warn("Failed to load durations", it) }
            .getOrDefault(java.util.Properties())
        return props.entries.mapNotNull { (k, v) ->
            val id = k.toString()
            val dur = v.toString().toLongOrNull() ?: return@mapNotNull null
            id to dur
        }.toMap()
    }

    private fun readMap(project: Project, key: String): Map<String, FavoriteRecord> {
        val raw = value(project, key).orEmpty()
        if (raw.isBlank()) return emptyMap()
        return raw.split(ITEM_SEP).mapNotNull { item ->
            val parts = item.split(FIELD_SEP, limit = 4)
            val id = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
            val updatedAt = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
            val archivedAt = parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.toLongOrNull()
            FavoriteRecord(id, updatedAt, title, archivedAt)
        }.associateBy { it.sessionId }
    }

    private fun writeMap(project: Project, key: String, map: Map<String, FavoriteRecord>) {
        if (map.isEmpty()) {
            putValue(project, key, null)
        } else {
            putValue(
                project,
                key,
                map.values.joinToString(ITEM_SEP) { r ->
                    val title = r.title?.replace("\n", " ")?.replace("\t", " ").orEmpty()
                    val updatedAt = r.updatedAt?.replace("\n", " ")?.replace("\t", " ").orEmpty()
                    val archivedAt = (r.archivedAt ?: "").toString()
                    "${r.sessionId}$FIELD_SEP$title$FIELD_SEP$updatedAt$FIELD_SEP$archivedAt"
                },
            )
        }
    }

    private fun readTitleMap(project: Project): Map<String, String> {
        val raw = value(project, TITLE_KEY).orEmpty()
        if (raw.isBlank()) return emptyMap()
        return raw.split(ITEM_SEP).mapNotNull { item ->
            val idx = item.indexOf(FIELD_SEP)
            if (idx <= 0) null else item.substring(0, idx) to item.substring(idx + 1)
        }.toMap().filterKeys { it.isNotBlank() }
    }

    private fun writeTitleMap(project: Project, map: Map<String, String>) {
        if (map.isEmpty()) {
            putValue(project, TITLE_KEY, null)
        } else {
            putValue(
                project,
                TITLE_KEY,
                map.entries.joinToString(ITEM_SEP) { (k, v) ->
                    "${k}$FIELD_SEP${v.replace("\n", " ").replace("\t", " ")}"
                },
            )
        }
    }

    // Escape text for pipe/tab-delimited storage: backslash first, then newline.
    // Prevents literal \n in user text from being confused with escaped newlines.
    private fun escapeText(s: String): String = s.replace("\\", "\\\\").replace("\n", "\\n")

    private fun unescapeText(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '\\' -> {
                        sb.append('\\')
                        i += 2
                    }

                    'n' -> {
                        sb.append('\n')
                        i += 2
                    }

                    else -> {
                        sb.append(s[i])
                        i++
                    }
                }
            } else {
                sb.append(s[i])
                i++
            }
        }
        return sb.toString()
    }

    private fun turnChangesFile(sessionId: String): String =
        TURN_CHANGES_FILE_PREFIX + sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json"

    @Synchronized
    private fun value(project: Project, key: String): String? =
        runCatching { PluginStateFiles.readProperties(project, STATE_FILE).getProperty(key) }
            .onFailure { log.warn("Failed to read plugin session state", it) }
            .getOrNull()

    @Synchronized
    private fun putValue(project: Project, key: String, value: String?) {
        runCatching {
            val properties = PluginStateFiles.readProperties(project, STATE_FILE)
            if (value == null) properties.remove(key) else properties.setProperty(key, value)
            PluginStateFiles.writeProperties(project, STATE_FILE, properties)
        }.onFailure { log.warn("Failed to persist plugin session state", it) }
    }
}

private data class StoredTurnChanges(
    val ordinal: Int? = null,
    val fromTools: Boolean? = null,
    val undone: Boolean? = null,
    val changes: List<StoredTurnChange>? = null,
)

private data class StoredTurnChange(
    val path: String? = null,
    val status: String? = null,
    val additions: Int? = null,
    val deletions: Int? = null,
    val beforeText: String? = null,
    val afterText: String? = null,
    val hasFullSnapshot: Boolean? = null,
    val beforeExists: Boolean? = null,
    val afterExists: Boolean? = null,
    val isMove: Boolean? = null,
    val previousPath: String? = null,
    val evidence: List<StoredChangeEvidence>? = null,
    val ledgerManaged: Boolean? = null,
    val ledgerReversible: Boolean? = null,
    val historyDiscontinuous: Boolean? = null,
)

private data class StoredChangeEvidence(
    val source: String? = null,
    val confidence: String? = null,
    val basis: String? = null,
    val callId: String? = null,
    val turnId: String? = null,
)

private fun ChangeEntry.toStored() = StoredTurnChange(
    path = path,
    status = status.name,
    additions = additions,
    deletions = deletions,
    beforeText = beforeText,
    afterText = afterText,
    hasFullSnapshot = hasFullSnapshot,
    beforeExists = beforeExists,
    afterExists = afterExists,
    isMove = isMove,
    previousPath = previousPath,
    ledgerManaged = ledgerManaged,
    ledgerReversible = ledgerReversible,
    historyDiscontinuous = historyDiscontinuous,
    evidence = evidence.map {
        StoredChangeEvidence(it.source.name, it.confidence.name, it.basis.name, it.callId, it.turnId)
    },
)

private fun StoredTurnChange.toChangeEntry(): ChangeEntry? {
    val path = path?.takeIf { it.isNotBlank() } ?: return null
    return ChangeEntry(
        path = path,
        status = runCatching { ChangeStatus.valueOf(status.orEmpty()) }.getOrDefault(ChangeStatus.MODIFIED),
        additions = additions ?: -1,
        deletions = deletions ?: -1,
        beforeText = beforeText,
        afterText = afterText,
        hasFullSnapshot = hasFullSnapshot == true,
        beforeExists = beforeExists,
        afterExists = afterExists,
        isMove = isMove == true,
        previousPath = previousPath,
        ledgerManaged = ledgerManaged == true,
        ledgerReversible = ledgerReversible == true,
        historyDiscontinuous = historyDiscontinuous == true,
        evidence = normalizedChangeEvidence(
            evidence.orEmpty().mapNotNull { stored ->
                val source = runCatching { ChangeEvidenceSource.valueOf(stored.source.orEmpty()) }.getOrNull()
                    ?: return@mapNotNull null
                val confidence =
                    runCatching { ChangeEvidenceConfidence.valueOf(stored.confidence.orEmpty()) }.getOrNull()
                        ?: return@mapNotNull null
                val basis = runCatching { ChangeEvidenceBasis.valueOf(stored.basis.orEmpty()) }.getOrNull()
                    ?: return@mapNotNull null
                ChangeEvidence(source, confidence, basis, stored.callId, stored.turnId)
            } + if (
                evidence?.isNotEmpty() == true &&
                evidence.any { stored ->
                    runCatching { ChangeEvidenceSource.valueOf(stored.source.orEmpty()) }.isFailure ||
                        runCatching { ChangeEvidenceConfidence.valueOf(stored.confidence.orEmpty()) }.isFailure ||
                        runCatching { ChangeEvidenceBasis.valueOf(stored.basis.orEmpty()) }.isFailure
                }
            ) {
                listOf(
                    ChangeEvidence(
                        source = ChangeEvidenceSource.WORKSPACE,
                        confidence = ChangeEvidenceConfidence.INFERRED,
                        basis = ChangeEvidenceBasis.UNPARSED_STORED,
                    ),
                )
            } else {
                emptyList()
            },
        ),
    )
}
