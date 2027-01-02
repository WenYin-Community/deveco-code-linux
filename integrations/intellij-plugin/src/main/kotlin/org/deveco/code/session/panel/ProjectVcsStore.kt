package org.deveco.code.session.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vcs.BranchChangeListener
import com.intellij.openapi.vcs.changes.ChangeListListener
import com.intellij.openapi.vfs.VirtualFileAdapter
import com.intellij.openapi.vfs.VirtualFileEvent
import com.intellij.openapi.vfs.VirtualFileManager
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.Timer

/**
 * Project-scoped VCS state, caches and IDE/VFS/SSE invalidation hub shared by
 * every [PanelDataStore] in the same project.
 *
 * Eliminates N-session duplication: regardless of how many main or side-chat
 * sessions are open, the project registers a single set of ChangeList,
 * BranchChange, VFS-invalidation and ACP VCS listeners, shares one
 * [ChangesSummaryCache] / [ChangesDetailCache], and only probes `/vcs` when at
 * least one changes panel is visible.
 */
@Service(Service.Level.PROJECT)
internal class ProjectVcsStore(private val project: Project) : Disposable {
    internal interface Consumer {
        fun onVcsProbed(
            previousAvailable: Boolean?,
            info: DevEcoHttpApi.VcsInfo?,
            identityChanged: Boolean,
            retryQueued: Boolean,
        )

        fun onVcsInvalidated(
            filters: Set<ChangesFilter>,
            clearVisible: Boolean,
            keepStale: Boolean,
            invalidateBranches: Boolean,
            scheduleRefresh: Boolean,
        )
    }

    private val log = Logger.getInstance(ProjectVcsStore::class.java)
    private val service: AcpClientService get() = project.getService(AcpClientService::class.java)
    private val projectRoot: String? = project.basePath?.replace('\\', '/')?.trimEnd('/')

    val summaryCache = ChangesSummaryCache()
    val detailCache = ChangesDetailCache()

    /** Whether this project is a git worktree; null until the first probe lands. */
    var vcsAvailable by mutableStateOf<Boolean?>(null)
        private set

    /** Branch/default-branch/HEAD identity; null until the probe succeeds. */
    var vcsInfo by mutableStateOf<DevEcoHttpApi.VcsInfo?>(null)
        private set

    /** True when `/vcs` itself failed; distinct from "not a git worktree". */
    var vcsProbeFailed by mutableStateOf(false)
        private set

    @Volatile
    private var disposed = false
    private var vcsRefreshPending = false

    private val consumers = CopyOnWriteArrayList<Consumer>()
    private val visibleConsumers = ConcurrentHashMap.newKeySet<Consumer>()
    private val vcsProbe = VcsProbeCoordinator(
        load = { service.vcsInfo() },
        execute = { task -> ApplicationManager.getApplication().executeOnPooledThread(task) },
        schedule = { action -> onEdt(action) },
        deliver = ::applyVcsProbe,
    )

    private val vcsDebounce = Timer(PanelMetrics.REFRESH_DEBOUNCE_MS.toInt()) {
        if (disposed) return@Timer
        if (visibleConsumers.isEmpty()) {
            vcsRefreshPending = true
            return@Timer
        }
        refreshVcsInfo()
    }.apply {
        isRepeats = false
    }

    private val vcsUpdatedListener: () -> Unit = {
        if (!disposed) onRefOrBranchChanged()
    }
    private val vcsIndexUpdatedListener: () -> Unit = {
        if (!disposed) onIndexChanged()
    }
    private val branchChangeListener = object : BranchChangeListener {
        override fun branchWillChange(branchName: String) {}

        override fun branchHasChanged(branchName: String) {
            if (!disposed) onRefOrBranchChanged()
        }
    }
    private val changeListListener = object : ChangeListListener {
        override fun changeListUpdateDone() {
            if (disposed) return
            invalidateSummaries(changeListUpdateFilters, clearVisible = false, invalidateBranches = false)
        }

        override fun changedFileStatusChanged() {
            if (disposed) return
            markSummariesStale(fileStatusFilters)
        }

        override fun unchangedFileStatusChanged() {
            if (disposed) return
            markSummariesStale(fileStatusFilters)
        }
    }
    private val vfsListener = object : VirtualFileAdapter() {
        override fun contentsChanged(event: VirtualFileEvent) = noteVfsInvalidation(event, deleted = false)

        override fun fileCreated(event: VirtualFileEvent) = noteVfsInvalidation(event, deleted = false)

        override fun fileDeleted(event: VirtualFileEvent) = noteVfsInvalidation(event, deleted = true)
    }

    init {
        service.addOnVcsUpdated(vcsUpdatedListener)
        service.addOnVcsIndexUpdated(vcsIndexUpdatedListener)
        runCatching {
            project.messageBus.connect(this).subscribe(ChangeListListener.TOPIC, changeListListener)
        }.onFailure { log.debug("panel: VCS change-list listener unavailable", it) }
        runCatching {
            project.messageBus.connect(this).subscribe(BranchChangeListener.VCS_BRANCH_CHANGED, branchChangeListener)
        }.onFailure { log.debug("panel: branch-change listener unavailable", it) }
        runCatching {
            VirtualFileManager.getInstance().addVirtualFileListener(vfsListener, this)
        }.onFailure { log.debug("panel: VFS listener unavailable", it) }
    }

    fun register(consumer: Consumer) {
        if (!consumers.contains(consumer)) consumers.add(consumer)
    }

    fun unregister(consumer: Consumer) {
        consumers.remove(consumer)
        onEdt {
            visibleConsumers.remove(consumer)
            if (visibleConsumers.isEmpty() && vcsDebounce.isRunning) {
                vcsRefreshPending = true
                vcsDebounce.stop()
            }
        }
    }

    fun setConsumerVisible(consumer: Consumer, visible: Boolean) {
        if (disposed) return
        if (visible) {
            visibleConsumers.add(consumer)
            if (vcsRefreshPending) {
                vcsRefreshPending = false
                refreshVcsInfo()
            }
        } else {
            visibleConsumers.remove(consumer)
            if (visibleConsumers.isEmpty() && vcsDebounce.isRunning) {
                vcsRefreshPending = true
                vcsDebounce.stop()
            }
        }
    }

    fun probeVcs() {
        if (vcsAvailable != null) return
        requestVcsInfo()
    }

    fun refreshVcsInfo() {
        if (disposed) return
        requestVcsInfo()
    }

    fun retryVcsProbe() {
        if (disposed) return
        summaryCache.invalidate(*worktreeChangeFilters.toTypedArray())
        vcsAvailable = null
        vcsProbeFailed = false
        val notify = {
            consumers.forEach { consumer ->
                consumer.onVcsInvalidated(
                    filters = worktreeChangeFilters,
                    clearVisible = true,
                    keepStale = false,
                    invalidateBranches = true,
                    scheduleRefresh = false,
                )
            }
        }
        if (ApplicationManager.getApplication().isDispatchThread) notify() else onEdt(notify)
        requestVcsInfo()
    }

    fun confirmGitAvailable() {
        if (vcsAvailable != true) vcsAvailable = true
    }

    fun markToolWriteStale() {
        if (disposed) return
        markSummariesStale(toolWriteFilters)
    }

    private fun requestVcsInfo() {
        if (disposed) return
        vcsProbe.request()
    }

    private fun applyVcsProbe(info: DevEcoHttpApi.VcsInfo?, retryQueued: Boolean) {
        if (disposed) return
        val previousAvailable = vcsAvailable
        var identityChanged = false
        if (info == null) {
            if (previousAvailable == null) {
                vcsProbeFailed = !retryQueued
            }
        } else {
            val previousInfo = vcsInfo
            identityChanged = previousInfo != null && vcsIdentityChanged(previousInfo, info)
            if (identityChanged) {
                summaryCache.invalidate(*worktreeChangeFilters.toTypedArray())
            }
            vcsInfo = info
            vcsAvailable = info.isGit
            vcsProbeFailed = false
        }
        consumers.forEach { consumer ->
            consumer.onVcsProbed(previousAvailable, info, identityChanged, retryQueued)
        }
    }

    private fun noteVfsInvalidation(event: VirtualFileEvent, deleted: Boolean) {
        if (disposed) return
        val path = event.file.path.replace('\\', '/')
        val invalidation = changesInvalidation(path) ?: return
        val gitMetadata = path.contains("/.git/")
        var inContent = gitMetadata || deleted
        var excluded = false
        if (!inContent) {
            val fileIndex = ProjectFileIndex.getInstance(project)
            inContent = fileIndex.isInContent(event.file)
            excluded = fileIndex.isExcluded(event.file)
        }
        if (!acceptsVfsInvalidation(path, projectRoot, inContent, excluded, deleted)) return
        if (invalidation.refreshVcsInfo) {
            scheduleVcsRefresh()
        }
        if (invalidation.keepStale) {
            markSummariesStale(invalidation.filters, invalidateBranches = invalidation.refreshVcsInfo)
        } else {
            invalidateSummaries(
                invalidation.filters,
                clearVisible = true,
                invalidateBranches = invalidation.refreshVcsInfo,
            )
        }
    }

    private fun onRefOrBranchChanged() {
        invalidateSummaries(worktreeChangeFilters, clearVisible = true, invalidateBranches = true)
        scheduleVcsRefresh()
    }

    private fun onIndexChanged() {
        markSummariesStale(fileStatusFilters)
    }

    private fun invalidateSummaries(filters: Set<ChangesFilter>, clearVisible: Boolean, invalidateBranches: Boolean) {
        summaryCache.invalidate(*filters.toTypedArray())
        onEdt {
            consumers.forEach { consumer ->
                consumer.onVcsInvalidated(
                    filters = filters,
                    clearVisible = clearVisible,
                    keepStale = false,
                    invalidateBranches = invalidateBranches,
                    scheduleRefresh = true,
                )
            }
        }
    }

    private fun markSummariesStale(filters: Set<ChangesFilter>, invalidateBranches: Boolean = false) {
        summaryCache.markStale(*filters.toTypedArray())
        onEdt {
            consumers.forEach { consumer ->
                consumer.onVcsInvalidated(
                    filters = filters,
                    clearVisible = false,
                    keepStale = true,
                    invalidateBranches = invalidateBranches,
                    scheduleRefresh = true,
                )
            }
        }
    }

    private fun scheduleVcsRefresh() {
        if (disposed) return
        onEdt {
            if (visibleConsumers.isEmpty()) {
                vcsRefreshPending = true
            } else {
                vcsDebounce.restart()
            }
        }
    }

    private fun onEdt(action: () -> Unit) = ApplicationManager.getApplication().invokeLater {
        if (!disposed && !project.isDisposed) action()
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        vcsDebounce.stop()
        visibleConsumers.clear()
        consumers.clear()
        runCatching { service.removeOnVcsUpdated(vcsUpdatedListener) }
        runCatching { service.removeOnVcsIndexUpdated(vcsIndexUpdatedListener) }
        runCatching { VirtualFileManager.getInstance().removeVirtualFileListener(vfsListener) }
    }

    companion object {
        fun getInstance(project: Project): ProjectVcsStore = project.getService(ProjectVcsStore::class.java)
    }
}

/**
 * Serializes `/vcs` probes while keeping only the newest request relevant.
 * A response stays in flight through its EDT delivery so a newer request can
 * only queue one follow-up probe and an obsolete response can never overwrite it.
 */
internal class VcsProbeCoordinator(
    private val load: () -> DevEcoHttpApi.VcsInfo?,
    private val execute: (() -> Unit) -> Unit,
    private val schedule: (() -> Unit) -> Unit,
    private val deliver: (DevEcoHttpApi.VcsInfo?, Boolean) -> Unit,
) {
    private val generation = AtomicLong(0)
    private val inFlight = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)

    fun request() {
        val requestGeneration = generation.incrementAndGet()
        if (!inFlight.compareAndSet(false, true)) {
            pending.set(true)
            return
        }
        execute {
            val info = runCatching { load() }.getOrNull()
            schedule {
                val current = requestGeneration == generation.get()
                val retryQueued = pending.get()
                var shouldRestart = !current
                try {
                    if (current) deliver(info, retryQueued)
                } finally {
                    inFlight.set(false)
                    if (pending.getAndSet(false)) shouldRestart = true
                    if (shouldRestart) request()
                }
            }
        }
    }
}
