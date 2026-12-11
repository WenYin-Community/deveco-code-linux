package org.deveco.code.session

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.deveco.code.session.panel.PanelState
import org.deveco.code.session.panel.withRestorableTabs
import org.deveco.code.util.PluginStateFiles
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class SessionViewStateStore(private val project: Project) : Disposable {
    private data class PersistedFileReference(
        var path: String? = null,
        var startLine: Int? = null,
        var endLine: Int? = null,
    )

    private data class PersistedAttachment(
        var name: String? = null,
        var path: String? = null,
        var mimeType: String? = null,
        var isImage: Boolean? = null,
    )

    private data class PersistedPromptPart(
        var type: String? = null,
        var text: String? = null,
        var path: String? = null,
        var uri: String? = null,
        var name: String? = null,
        var mimeType: String? = null,
        var audience: String? = null,
    )

    private data class PersistedView(
        var promptBookmarks: MutableList<String>? = null,
        var viewedTurnIds: MutableList<String>? = null,
        var findQuery: String? = null,
        var draft: String? = null,
        var promptParts: MutableList<PersistedPromptPart>? = null,
        var textFollowsContext: Boolean? = null,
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

    private data class PersistedState(var sessions: MutableMap<String, PersistedView>? = null)

    private val states = ConcurrentHashMap<String, SessionViewState>()
    private val persisted = (
        PluginStateFiles.readJson(project, STATE_FILE, PersistedState::class.java)
            ?: PersistedState()
        ).also { state ->
        // Gson bypasses constructors: old or externally edited files may omit
        // `sessions`. Normalize once instead of null-checking every reader.
        state.sessions = state.sessions ?: mutableMapOf()
        // Tabs whose kind this build cannot resolve would take the whole
        // session composition down on first render; prune them up front.
        state.sessions?.values?.forEach { view -> view.panel = view.panel?.withRestorableTabs() }
    }
    private val persistedSessions = persisted.sessions ?: mutableMapOf<String, PersistedView>().also {
        persisted.sessions = it
    }
    private val persistenceLock = Any()
    private val dirty = AtomicBoolean(false)
    private val flushScheduled = AtomicBoolean(false)
    private var scheduledFlush: ScheduledFuture<*>? = null
    private val log = Logger.getInstance(SessionViewStateStore::class.java)

    fun get(sessionId: String): SessionViewState? {
        states[sessionId]?.let { return it }
        val restored = synchronized(persistenceLock) {
            persistedSessions[sessionId]?.let { view ->
                view.toSessionViewState()
            }
        } ?: return null
        return states.putIfAbsent(sessionId, restored) ?: restored
    }

    /** A side chat's owner is already recorded in its owner's persisted panel tabs. */
    fun sideChatOwner(sessionId: String): String? {
        fun PanelState?.containsSideChat(): Boolean = this?.tabs?.any { tab ->
            tab.type == org.deveco.code.session.panel.PanelTabType.SIDE_CHAT &&
                tabState(tab.id).sideChatSessionId == sessionId
        } == true
        states.entries.firstOrNull { it.value.panel.containsSideChat() }?.key?.let { return it }
        synchronized(persistenceLock) {
            return persistedSessions.entries.firstOrNull { it.value.panel.containsSideChat() }?.key
        }
    }

    fun save(sessionId: String, state: SessionViewState) {
        update(sessionId) { state }
    }

    // Atomic read-modify-write: multiple writers touch one session's state
    // (draft from the editor, selectedModelId from the controller), and a
    // plain get+save pair could drop a concurrent field update. A null
    // return removes the entry.
    fun update(sessionId: String, transform: (SessionViewState?) -> SessionViewState?) {
        var changed = false
        states.compute(sessionId) { _, existing ->
            val next = transform(existing)
            changed = synchronized(persistenceLock) { updatePersistedLocked(sessionId, next) }
            next
        }
        if (changed) scheduleFlush()
    }

    fun remove(sessionId: String) {
        states.remove(sessionId)
        val changed = synchronized(persistenceLock) {
            persistedSessions.remove(sessionId) != null
        }
        if (changed) scheduleFlush()
    }

    private fun updatePersistedLocked(sessionId: String, state: SessionViewState?): Boolean {
        val next = state?.toPersistedView() ?: PersistedView()
        val current = persistedSessions[sessionId]
        if (current == next) return false
        if (isEmpty(next)) {
            persistedSessions.remove(sessionId)
        } else {
            persistedSessions[sessionId] = next
        }
        return true
    }

    private fun scheduleFlush() {
        dirty.set(true)
        if (!flushScheduled.compareAndSet(false, true)) return
        // Drafts now live in this projection, so every keystroke must not hit
        // the disk. Coalesce a short burst into one atomic write; dispose()
        // still performs one synchronous last write.
        scheduledFlush = AppExecutorUtil.getAppScheduledExecutorService().schedule(
            { drainScheduledFlush() },
            FLUSH_DELAY_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun drainScheduledFlush() {
        try {
            if (projectDisposed()) return
            dirty.set(false)
            flushSnapshot()
        } finally {
            flushScheduled.set(false)
            scheduledFlush = null
        }
        if (dirty.get()) scheduleFlush()
    }

    private fun flushSnapshot() {
        val snapshot = synchronized(persistenceLock) {
            PersistedState(
                sessions = persistedSessions.mapValues { (_, view) -> view.copy() }.toMutableMap(),
            )
        }
        runCatching { PluginStateFiles.writeJson(project, STATE_FILE, snapshot) }
            .onFailure { log.warn("Failed to persist session view state", it) }
    }

    private fun projectDisposed(): Boolean = runCatching { project.isDisposed }.getOrDefault(false)

    override fun dispose() {
        scheduledFlush?.cancel(false)
        scheduledFlush = null
        flushScheduled.set(false)
        if (dirty.getAndSet(false)) flushSnapshot()
    }

    private fun PersistedView.copy(): PersistedView = PersistedView(
        promptBookmarks = promptBookmarks?.toMutableList(),
        viewedTurnIds = viewedTurnIds?.toMutableList(),
        findQuery = findQuery,
        draft = draft,
        promptParts = promptParts?.toMutableList(),
        textFollowsContext = textFollowsContext,
        fileReferences = fileReferences?.toMutableList(),
        attachments = attachments?.toMutableList(),
        anchorMessageId = anchorMessageId,
        firstVisibleItemIndex = firstVisibleItemIndex,
        firstVisibleItemOffset = firstVisibleItemOffset,
        followTail = followTail,
        expandedThoughts = expandedThoughts?.toMutableMap(),
        expandedTools = expandedTools?.toMutableMap(),
        previewFilePath = previewFilePath,
        previewLine = previewLine,
        previewOffset = previewOffset,
        previewLimit = previewLimit,
        previewProportion = previewProportion,
        panel = panel,
    )

    private fun SessionViewState.toPersistedView(): PersistedView = PersistedView(
        promptBookmarks = promptBookmarks.toMutableList(),
        viewedTurnIds = viewedTurnIds.toMutableList(),
        findQuery = findQuery,
        draft = draft.takeIf { it.isNotEmpty() }?.take(MAX_DRAFT_CHARS),
        promptParts = promptParts.takeLast(MAX_PROMPT_PARTS).mapNotNull { part ->
            when (part) {
                is PromptPart.Text -> PersistedPromptPart(
                    type = "text",
                    text = part.text.take(MAX_DRAFT_CHARS),
                    audience = part.audience.name,
                )

                is PromptPart.Image -> PersistedPromptPart(
                    type = "image",
                    path = part.path,
                    name = part.name,
                    mimeType = part.mimeType,
                )

                is PromptPart.ResourceLink -> PersistedPromptPart(
                    type = "link",
                    uri = part.uri,
                    name = part.name,
                )

                is PromptPart.Resource.Text -> PersistedPromptPart(
                    type = "resource-text",
                    text = part.text.take(MAX_DRAFT_CHARS),
                    uri = part.uri,
                    name = part.name,
                    mimeType = part.mimeType,
                )

                is PromptPart.Resource.Blob -> PersistedPromptPart(
                    type = "resource-blob",
                    text = part.base64Content,
                    uri = part.uri,
                    name = part.name,
                    mimeType = part.mimeType,
                )
            }
        }.toMutableList(),
        textFollowsContext = textFollowsContext,
        anchorMessageId = anchorMessageId,
        firstVisibleItemIndex = firstVisibleItemIndex,
        firstVisibleItemOffset = firstVisibleItemOffset,
        followTail = followTail,
        expandedThoughts = expandedThoughts.entries.toList().takeLast(MAX_EXPANDED_IDS)
            .associate { (key, value) -> key to value }
            .toMutableMap(),
        expandedTools = expandedTools.entries.toList().takeLast(MAX_EXPANDED_IDS)
            .associate { (key, value) -> key to value }
            .toMutableMap(),
        previewFilePath = previewFilePath,
        previewLine = previewLine,
        previewOffset = previewOffset,
        previewLimit = previewLimit,
        previewProportion = previewProportion,
        panel = panel,
    )

    private fun PersistedView.toSessionViewState(): SessionViewState = SessionViewState.initial().copy(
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
        panel = panel,
        draft = draft.orEmpty(),
        promptParts = restoredPromptParts(),
        textFollowsContext = textFollowsContext == true,
        promptBookmarks = promptBookmarks.orEmpty().toSet(),
        viewedTurnIds = viewedTurnIds.orEmpty().toSet(),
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

    private fun isEmpty(view: PersistedView): Boolean = view.promptBookmarks.isNullOrEmpty() &&
        view.viewedTurnIds.isNullOrEmpty() &&
        view.findQuery.isNullOrEmpty() &&
        view.draft.isNullOrEmpty() &&
        view.promptParts.isNullOrEmpty() &&
        view.fileReferences.isNullOrEmpty() &&
        view.attachments.isNullOrEmpty() &&
        view.anchorMessageId == null &&
        (view.firstVisibleItemIndex ?: 0) == 0 &&
        (view.firstVisibleItemOffset ?: 0) == 0 &&
        (view.followTail ?: true) &&
        view.expandedThoughts.isNullOrEmpty() &&
        view.expandedTools.isNullOrEmpty() &&
        view.previewFilePath == null &&
        view.previewLine == null &&
        view.previewOffset == null &&
        view.previewLimit == null &&
        (view.previewProportion ?: 0f) == 0f &&
        view.panel == null

    private companion object {
        const val STATE_FILE = "session-view-state.json"
        const val FLUSH_DELAY_MS = 400L
        const val MAX_DRAFT_CHARS = 64 * 1024
        const val MAX_PROMPT_PARTS = 30
        const val MAX_EXPANDED_IDS = 300
    }
}
