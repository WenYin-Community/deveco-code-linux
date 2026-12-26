package org.deveco.code.session

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.panel.withRestorableTabs
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Project-level view state: a small index stays in memory, while each session's
 * body lives in its own hashed file and is loaded on first access.
 */
internal class SessionViewStateStore(private val project: Project) : Disposable {
    private class SessionSlot {
        var generation = 0L
        var dirty = false
        var pendingView: PersistedView? = null
        var persistedView: PersistedView? = null
        var flushTask: ScheduledFuture<*>? = null
    }

    private val log = Logger.getInstance(SessionViewStateStore::class.java)
    private val lock = Any()
    private val lru = object : LinkedHashMap<String, SessionViewState>(
        SessionViewStateLimits.MAX_CACHED_STATES,
        0.75f,
        true,
    ) {}
    private val slots = HashMap<String, SessionSlot>()
    private val sessions = LinkedHashMap<String, IndexedSession>()
    private val removedSessions = HashSet<String>()
    private val sideChatOwners = LinkedHashMap<String, String>()
    private var indexDirty = false
    private var indexFlushTask: ScheduledFuture<*>? = null
    private var indexRebuildScheduled = false
    private var disposed = false

    init {
        synchronized(lock) {
            initializeLocked()
        }
    }

    fun get(sessionId: String): SessionViewState? = synchronized(lock) {
        if (sessionId.isBlank() || disposed || sessionId in removedSessions) return null
        lru[sessionId]?.let { state ->
            touchLocked(sessionId, state)
            return state
        }
        loadStateLocked(sessionId)?.also { state ->
            touchLocked(sessionId, state)
        }
    }

    /** Owner lookup uses only the in-memory index; it never scans session files. */
    fun sideChatOwner(sessionId: String): String? = synchronized(lock) {
        sideChatOwners[sessionId]
    }

    fun save(sessionId: String, state: SessionViewState) {
        update(sessionId) { state }
    }

    /**
     * Atomic read-modify-write for one session. Only persisted-field changes
     * mark the slot dirty; process-only fields such as queued prompts stay in
     * memory without rewriting the file.
     */
    fun update(sessionId: String, transform: (SessionViewState?) -> SessionViewState?) {
        synchronized(lock) {
            if (sessionId.isBlank() || disposed || sessionId in removedSessions) return
            val slot = slotLocked(sessionId)
            val previous = lru[sessionId] ?: loadStateLocked(sessionId)
            val next = transform(previous) ?: run {
                removeLocked(sessionId, slot)
                return
            }
            val previousPersisted = slot.persistedView ?: previous?.toPersistedView() ?: PersistedView()
            val nextPersisted = next.toPersistedView()
            val previousIndexed = previous?.toPersistedView() ?: PersistedView()
            lru[sessionId] = next

            if (nextPersisted.isEffectivelyEmpty()) {
                clearPersistedLocked(sessionId, slot)
                mergeSideChatsLocked(sessionId, previousIndexed, nextPersisted)
                evictLocked()
                return
            }

            updateIndexEntryLocked(sessionId, nextPersisted.hasUserInput(), System.currentTimeMillis())
            mergeSideChatsLocked(sessionId, previousIndexed, nextPersisted)

            if (nextPersisted == previousPersisted) {
                if (slot.dirty) {
                    slot.generation++
                    cancelFlushLocked(slot)
                    slot.dirty = false
                    slot.pendingView = null
                }
                markIndexDirtyLocked()
            } else {
                slot.generation++
                cancelFlushLocked(slot)
                slot.dirty = true
                slot.pendingView = nextPersisted
                scheduleSessionFlushLocked(sessionId, slot, slot.generation)
            }
            evictLocked()
        }
    }

    /** Synchronous delete: file, index entry and side-chat owners leave together. */
    fun remove(sessionId: String) {
        synchronized(lock) {
            if (sessionId.isBlank()) return
            removedSessions.add(sessionId)
            removeLocked(sessionId, slotLocked(sessionId))
        }
    }

    override fun dispose() {
        synchronized(lock) {
            if (disposed) return
            disposed = true
            slots.forEach { (_, slot) ->
                cancelFlushLocked(slot)
            }
            slots.forEach { (sessionId, slot) ->
                if (slot.dirty) flushSessionLocked(sessionId, slot, slot.generation)
            }
            indexFlushTask?.cancel(false)
            indexFlushTask = null
            if (indexDirty) writeIndexLocked()
        }
    }

    private fun initializeLocked() {
        val read = SessionViewStateFiles.readIndex(project)
        if (read.index != null) {
            installIndexLocked(read.index)
            log.info("view-state index loaded sessions=${sessions.size} bytes=${read.bytes}")
            pruneLocked()
            if (indexDirty) writeIndexLocked()
            return
        }
        if (read.corrupt) {
            quarantineLocked("index", SessionViewStateFiles.indexFile(project), read.error)
        }

        installIndexLocked(SessionViewIndex(schemaVersion = SessionViewStateFiles.SCHEMA_VERSION))
        if (SessionViewStateFiles.listSessionFiles(project).isNotEmpty()) {
            log.info("view-state index loaded sessions=0 bytes=0")
            scheduleIndexRebuildLocked()
        } else {
            indexDirty = true
            writeIndexLocked()
            log.info("view-state index loaded sessions=0 bytes=${indexBytesLocked()}")
        }
    }

    private fun installIndexLocked(index: SessionViewIndex) {
        sessions.clear()
        sessions.putAll(index.sessions.orEmpty())
        sideChatOwners.clear()
        sideChatOwners.putAll(index.sideChatOwners.orEmpty())
        indexDirty = false
    }

    private fun loadStateLocked(sessionId: String): SessionViewState? {
        lru[sessionId]?.let { return it }
        val slot = slotLocked(sessionId)
        val read = SessionViewStateFiles.readSession(project, sessionId)
        if (read.missing) {
            removeIndexEntryLocked(sessionId)
            return null
        }
        if (read.corrupt) {
            quarantineLocked(sessionId, SessionViewStateFiles.sessionFile(project, sessionId), read.error)
            removeIndexEntryLocked(sessionId)
            return null
        }
        val file = read.file ?: return null
        val view = file.view ?: return null
        // Tabs whose kind this build cannot resolve would take the whole
        // session composition down on first render; prune them up front.
        view.panel = view.panel?.withRestorableTabs()
        val state = view.toSessionViewState()
        slot.persistedView = view.normalized()
        lru[sessionId] = state
        updateIndexEntryLocked(sessionId, view.hasUserInput(), System.currentTimeMillis())
        mergeSideChatsLocked(sessionId, PersistedView(), view)
        log.info("view-state session loaded id=$sessionId bytes=${read.bytes}")
        evictLocked()
        return state
    }

    private fun touchLocked(sessionId: String, state: SessionViewState) {
        val entry = sessions[sessionId]
        if (entry != null) {
            entry.lastAccessedAt = System.currentTimeMillis()
            markIndexDirtyLocked()
            return
        }
        val view = state.toPersistedView()
        if (view.isEffectivelyEmpty()) return
        updateIndexEntryLocked(sessionId, view.hasUserInput(), System.currentTimeMillis())
    }

    private fun updateIndexEntryLocked(sessionId: String, hasUserInput: Boolean, accessedAt: Long) {
        val expectedFile = SessionViewStateFiles.sessionFileName(sessionId)
        val entry = sessions[sessionId]
        if (entry == null) {
            sessions[sessionId] = IndexedSession(
                file = expectedFile,
                lastAccessedAt = accessedAt,
                hasUserInput = hasUserInput,
            )
            markIndexDirtyLocked()
            return
        }
        if (entry.file != expectedFile) {
            entry.file = expectedFile
            markIndexDirtyLocked()
        }
        if (entry.lastAccessedAt != accessedAt) {
            entry.lastAccessedAt = accessedAt
            markIndexDirtyLocked()
        }
        if (entry.hasUserInput != hasUserInput) {
            entry.hasUserInput = hasUserInput
            markIndexDirtyLocked()
        }
    }

    private fun removeIndexEntryLocked(sessionId: String) {
        var changed = false
        if (sessions.remove(sessionId) != null) changed = true
        if (removeSideChatsForOwnerLocked(sessionId)) changed = true
        if (changed) {
            markIndexDirtyLocked()
        }
    }

    private fun mergeSideChatsLocked(ownerSessionId: String, previous: PersistedView, next: PersistedView) {
        val before = previous.sideChatSessionIds()
        val after = next.sideChatSessionIds()
        var changed = false
        (before - after).forEach { sideChatId ->
            if (sideChatOwners[sideChatId] == ownerSessionId) {
                sideChatOwners.remove(sideChatId)
                changed = true
            }
        }
        (after - before).forEach { sideChatId ->
            if (sideChatOwners[sideChatId] != ownerSessionId) {
                sideChatOwners[sideChatId] = ownerSessionId
                changed = true
            }
        }
        if (changed) markIndexDirtyLocked()
    }

    private fun removeSideChatsForOwnerLocked(ownerSessionId: String): Boolean {
        var changed = false
        val iterator = sideChatOwners.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value == ownerSessionId) {
                iterator.remove()
                changed = true
            }
        }
        return changed
    }

    private fun clearPersistedLocked(sessionId: String, slot: SessionSlot) {
        val hadIndex = sessions.containsKey(sessionId)
        val path = SessionViewStateFiles.sessionFile(project, sessionId)
        val hadFile = Files.isRegularFile(path)
        if (!slot.dirty && !hadIndex && !hadFile) {
            slot.persistedView = PersistedView()
            return
        }
        slot.generation++
        cancelFlushLocked(slot)
        slot.dirty = false
        slot.pendingView = null
        slot.persistedView = PersistedView()
        val deleted = SessionViewStateFiles.deleteSession(project, sessionId)
        if (hadFile && !deleted) {
            log.warn("Failed to delete empty session view state id=$sessionId file=$path")
        }
        sessions.remove(sessionId)
        removeSideChatsForOwnerLocked(sessionId)
        markIndexDirtyLocked()
        writeIndexLocked()
    }

    private fun removeLocked(sessionId: String, slot: SessionSlot) {
        slot.generation++
        cancelFlushLocked(slot)
        slot.dirty = false
        slot.pendingView = null
        slot.persistedView = null
        lru.remove(sessionId)
        val path = SessionViewStateFiles.sessionFile(project, sessionId)
        val hadFile = Files.isRegularFile(path)
        val deleted = SessionViewStateFiles.deleteSession(project, sessionId)
        if (hadFile && !deleted) {
            log.warn("Failed to delete session view state id=$sessionId file=$path")
        }
        sessions.remove(sessionId)
        removeSideChatsForOwnerLocked(sessionId)
        markIndexDirtyLocked()
        writeIndexLocked()
        slots.remove(sessionId)
    }

    private fun scheduleSessionFlushLocked(sessionId: String, slot: SessionSlot, generation: Long) {
        val scheduled = runCatching {
            AppExecutorUtil.getAppScheduledExecutorService().schedule(
                {
                    synchronized(lock) {
                        slot.flushTask = null
                        if (disposed || projectDisposed()) return@synchronized
                        flushSessionLocked(sessionId, slot, generation)
                    }
                },
                SessionViewStateLimits.FLUSH_DELAY_MS,
                TimeUnit.MILLISECONDS,
            )
        }.onFailure { log.warn("Failed to schedule session view state flush id=$sessionId", it) }
        slot.flushTask = scheduled.getOrNull()
    }

    private fun flushSessionLocked(sessionId: String, slot: SessionSlot, generation: Long) {
        if (generation != slot.generation || !slot.dirty) return
        val view = slot.pendingView ?: return
        val error = runCatching {
            SessionViewStateFiles.writeSession(project, sessionId, System.currentTimeMillis(), view)
        }.exceptionOrNull()
        if (error != null) {
            log.warn("Failed to persist session view state id=$sessionId", error)
            return
        }
        slot.dirty = false
        slot.pendingView = null
        slot.persistedView = view
        updateIndexEntryLocked(sessionId, view.hasUserInput(), System.currentTimeMillis())
        pruneLocked()
        if (indexDirty) writeIndexLocked()
    }

    private fun cancelFlushLocked(slot: SessionSlot) {
        slot.flushTask?.cancel(false)
        slot.flushTask = null
    }

    private fun evictLocked() {
        while (lru.size > SessionViewStateLimits.MAX_CACHED_STATES) {
            val eldest = lru.entries.firstOrNull() ?: return
            val sessionId = eldest.key
            val slot = slots[sessionId]
            if (slot != null && (slot.dirty || slot.flushTask != null)) {
                if (slot.dirty) {
                    flushSessionLocked(sessionId, slot, slot.generation)
                }
                if (slot.dirty) {
                    lru[sessionId]
                    return
                }
                cancelFlushLocked(slot)
            }
            lru.remove(sessionId)
            if (slot != null) slots.remove(sessionId)
        }
    }

    private fun markIndexDirtyLocked() {
        indexDirty = true
        scheduleIndexFlushLocked()
    }

    private fun scheduleIndexFlushLocked() {
        if (disposed || indexFlushTask != null) return
        indexFlushTask = runCatching {
            AppExecutorUtil.getAppScheduledExecutorService().schedule(
                {
                    synchronized(lock) {
                        indexFlushTask = null
                        if (disposed || projectDisposed() || !indexDirty) return@synchronized
                        writeIndexLocked()
                    }
                },
                SessionViewStateLimits.FLUSH_DELAY_MS,
                TimeUnit.MILLISECONDS,
            )
        }.onFailure {
            log.warn("Failed to schedule session view state index flush", it)
        }.getOrNull()
    }

    private fun writeIndexLocked(): Boolean {
        val snapshot = SessionViewIndex(
            schemaVersion = SessionViewStateFiles.SCHEMA_VERSION,
            sessions = LinkedHashMap(sessions),
            sideChatOwners = LinkedHashMap(sideChatOwners),
        )
        val error = runCatching {
            SessionViewStateFiles.writeIndex(project, snapshot)
        }.exceptionOrNull()
        if (error != null) {
            log.warn("Failed to persist session view state index", error)
            return false
        }
        indexDirty = false
        indexFlushTask?.cancel(false)
        indexFlushTask = null
        return true
    }

    private fun pruneLocked() {
        val files = SessionViewStateFiles.listSessionFiles(project)
        var fileCount = files.size
        var totalBytes = files.sumOf { SessionViewStateFiles.fileSize(it) }
        if (fileCount <= SessionViewStateLimits.MAX_SESSION_FILES &&
            totalBytes <= SessionViewStateLimits.MAX_TOTAL_BYTES
        ) {
            return
        }

        val lastActive = runCatching { SessionStorage.lastActiveSessionId(project) }.getOrNull()
        val protected = (lru.keys + slots.filterValues { it.dirty }.keys + listOfNotNull(lastActive))
            .toMutableSet()
        val candidates = sessions.entries
            .filter { it.key !in protected }
            .sortedWith(compareBy({ it.value.lastAccessedAt }, { it.key }))
        var removed = 0
        var protectedUserInput = 0

        for ((sessionId, entry) in candidates) {
            if (fileCount <= SessionViewStateLimits.MAX_SESSION_FILES &&
                totalBytes <= SessionViewStateLimits.MAX_TOTAL_BYTES
            ) {
                break
            }
            val path = SessionViewStateFiles.sessionFile(project, sessionId)
            if (!Files.isRegularFile(path)) continue
            if (entry.hasUserInput) {
                protectedUserInput++
                continue
            }
            val read = SessionViewStateFiles.readSessionFile(path)
            val view = read.file?.view ?: continue
            if (view.hasUserInput()) {
                entry.hasUserInput = true
                protectedUserInput++
                markIndexDirtyLocked()
                continue
            }
            if (!SessionViewStateFiles.deleteSession(project, sessionId)) continue
            sessions.remove(sessionId)
            removeSideChatsForOwnerLocked(sessionId)
            fileCount = (fileCount - 1).coerceAtLeast(0)
            totalBytes = (totalBytes - read.bytes).coerceAtLeast(0)
            removed++
            markIndexDirtyLocked()
        }

        if (removed > 0) {
            log.info("view-state pruned removed=$removed remaining=$fileCount bytes=$totalBytes")
        }
        if (fileCount > SessionViewStateLimits.MAX_SESSION_FILES ||
            totalBytes > SessionViewStateLimits.MAX_TOTAL_BYTES
        ) {
            log.warn("view-state over budget protectedUserInput=$protectedUserInput")
        }
    }

    private fun scheduleIndexRebuildLocked() {
        if (indexRebuildScheduled || disposed) return
        val files = SessionViewStateFiles.listSessionFiles(project)
        if (files.isEmpty()) return
        indexRebuildScheduled = true
        val scheduled = runCatching {
            AppExecutorUtil.getAppExecutorService().execute {
                rebuildIndex(files)
            }
        }
        scheduled.onFailure {
            indexRebuildScheduled = false
            log.warn("Failed to schedule session view state index rebuild", it)
        }
    }

    private fun rebuildIndex(files: List<Path>) {
        val recoveredSessions = LinkedHashMap<String, IndexedSession>()
        val recoveredOwners = LinkedHashMap<String, String>()
        try {
            files.forEach { path ->
                if (disposed) return
                val read = SessionViewStateFiles.readSessionFile(path)
                val file = read.file
                if (file == null) {
                    if (read.corrupt) {
                        val target = SessionViewStateFiles.quarantine(path)
                        log.warn(
                            "view-state corrupt id=index-rebuild file=$path " +
                                "action=quarantine target=$target",
                        )
                    }
                    return@forEach
                }
                val sessionId = file.sessionId?.takeIf { it.isNotBlank() } ?: return@forEach
                if (path.fileName.toString() != SessionViewStateFiles.sessionFileName(sessionId)) {
                    val target = SessionViewStateFiles.quarantine(path)
                    log.warn(
                        "view-state corrupt id=$sessionId file=$path " +
                            "action=quarantine target=$target",
                    )
                    return@forEach
                }
                val view = file.view ?: return@forEach
                val accessedAt = runCatching { Files.getLastModifiedTime(path).toMillis() }
                    .getOrDefault(System.currentTimeMillis())
                recoveredSessions[sessionId] = IndexedSession(
                    file = SessionViewStateFiles.sessionFileName(sessionId),
                    lastAccessedAt = accessedAt,
                    hasUserInput = view.hasUserInput(),
                )
                view.sideChatSessionIds().forEach { sideChatId ->
                    recoveredOwners[sideChatId] = sessionId
                }
            }
        } finally {
            synchronized(lock) {
                if (!disposed) {
                    recoveredSessions.forEach { (sessionId, entry) ->
                        if (!sessions.containsKey(sessionId)) sessions[sessionId] = entry
                    }
                    recoveredOwners.forEach { (sideChatId, ownerSessionId) ->
                        if (!sideChatOwners.containsKey(sideChatId)) {
                            sideChatOwners[sideChatId] = ownerSessionId
                        }
                    }
                    markIndexDirtyLocked()
                    pruneLocked()
                    writeIndexLocked()
                }
                indexRebuildScheduled = false
            }
        }
    }

    private fun slotLocked(sessionId: String): SessionSlot = slots.getOrPut(sessionId) { SessionSlot() }

    private fun quarantineLocked(id: String, path: Path, error: Throwable?) {
        val target = SessionViewStateFiles.quarantine(path)
        val message = "view-state corrupt id=$id file=$path action=quarantine target=$target"
        if (error == null) log.warn(message) else log.warn(message, error)
    }

    private fun indexBytesLocked(): Long = SessionViewStateFiles.fileSize(SessionViewStateFiles.indexFile(project))

    private fun projectDisposed(): Boolean = runCatching { project.isDisposed }.getOrDefault(false)
}
