package org.deveco.code.session.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.intellij.openapi.application.ApplicationManager
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import java.util.concurrent.atomic.AtomicLong

/**
 * Runtime-only state behind the commit and branch pickers, owned by one
 * [PanelDataStore]. Selections are keyed by changes-tab id so switching panel
 * tabs keeps them; the map dies with the store and is never persisted.
 */
internal class ChangesVcsController(
    private val fetchBranches: () -> DevEcoHttpApi.VcsBranchList?,
    private val fetchCommits: (limit: Int, cursor: String?) -> DevEcoHttpApi.VcsCommitPage?,
    private val background: (() -> Unit) -> Unit,
    private val main: (() -> Unit) -> Unit,
    private val isDisposed: () -> Boolean = { false },
    private val onChanged: () -> Unit = {},
) {
    var selections by mutableStateOf<Map<String, ChangesSelection>>(emptyMap())
        private set

    var branches by mutableStateOf<DevEcoHttpApi.VcsBranchList?>(null)
        private set
    var branchesLoading by mutableStateOf(false)
        private set
    var branchesFailed by mutableStateOf(false)
        private set
    var branchesLoaded by mutableStateOf(false)
        private set

    var commits by mutableStateOf<List<DevEcoHttpApi.VcsCommitSummary>>(emptyList())
        private set
    var commitsHeadOid by mutableStateOf<String?>(null)
        private set
    var commitsNextCursor by mutableStateOf<String?>(null)
        private set
    var commitsLoading by mutableStateOf(false)
        private set
    var commitsFailed by mutableStateOf(false)
        private set
    var commitsLoaded by mutableStateOf(false)
        private set

    private val branchesGeneration = AtomicLong(0)
    private val commitsGeneration = AtomicLong(0)

    fun selection(tabId: String): ChangesSelection = selections[tabId] ?: ChangesSelection()

    /**
     * Seeds a tab's selection from persisted tab state on first mount. An
     * existing runtime selection survives tab switches; a target written back
     * by this tab's picker is mirrored so both copies stay equal.
     */
    fun activate(tabId: String, persistedTargetRef: String?): ChangesSelection {
        val existing = selections[tabId]
        if (existing == null) {
            val seeded = ChangesSelection(branchTargetRef = persistedTargetRef)
            selections = selections + (tabId to seeded)
            return seeded
        }
        if (persistedTargetRef != null && existing.branchTargetRef != persistedTargetRef) {
            val synced = existing.copy(branchTargetRef = persistedTargetRef)
            selections = selections + (tabId to synced)
            return synced
        }
        return existing
    }

    fun setSelection(tabId: String, selection: ChangesSelection): ChangesSelection {
        if (selections[tabId] != selection) selections = selections + (tabId to selection)
        return selection
    }

    /** Branch tables can change underneath a persisted selection; reload on refs. */
    fun invalidateBranches() {
        branchesLoaded = false
    }

    fun loadBranches(force: Boolean = false) {
        if (isDisposed()) return
        if (!force && (branchesLoading || branchesLoaded)) return
        val request = branchesGeneration.incrementAndGet()
        branchesLoading = true
        branchesFailed = false
        background {
            val result = runCatching { fetchBranches() }
            main {
                if (isDisposed() || request != branchesGeneration.get()) return@main
                branchesLoading = false
                val value = result.getOrNull()
                if (value == null) {
                    // Keep the last good list; an open picker stays usable.
                    branchesFailed = true
                    onChanged()
                    return@main
                }
                branches = value
                branchesLoaded = true
                branchesFailed = false
                onChanged()
            }
        }
    }

    fun loadCommits(reset: Boolean = true) {
        if (isDisposed()) return
        if (!reset) {
            val cursor = commitsNextCursor ?: return
            if (commitsLoading) return
            val request = commitsGeneration.get()
            val anchor = commitsHeadOid
            commitsLoading = true
            commitsFailed = false
            background {
                val page = runCatching { fetchCommits(COMMIT_PAGE_SIZE, cursor) }.getOrNull()
                main {
                    if (isDisposed() || request != commitsGeneration.get()) return@main
                    commitsLoading = false
                    if (page == null) {
                        commitsFailed = true
                        return@main
                    }
                    if (page.headOid != anchor) {
                        // HEAD moved while paging: restart from the new head so
                        // the visible list cannot mix two histories.
                        commitsNextCursor = null
                        loadCommits(reset = true)
                        return@main
                    }
                    val known = commits.mapTo(HashSet()) { it.oid }
                    commits = commits + page.commits.filter { it.oid !in known }
                    commitsNextCursor = page.nextCursor
                }
            }
            return
        }
        val request = commitsGeneration.incrementAndGet()
        commits = emptyList()
        commitsHeadOid = null
        commitsNextCursor = null
        commitsLoaded = false
        commitsLoading = true
        commitsFailed = false
        background {
            val page = runCatching { fetchCommits(COMMIT_PAGE_SIZE, null) }.getOrNull()
            main {
                if (isDisposed() || request != commitsGeneration.get()) return@main
                commitsLoading = false
                if (page == null) {
                    commitsFailed = true
                    return@main
                }
                commits = page.commits
                commitsHeadOid = page.headOid
                commitsNextCursor = page.nextCursor
                commitsFailed = false
                commitsLoaded = true
            }
        }
    }

    companion object {
        private const val COMMIT_PAGE_SIZE = 30

        fun forService(
            service: AcpClientService,
            isDisposed: () -> Boolean,
            onChanged: () -> Unit,
        ): ChangesVcsController = ChangesVcsController(
            fetchBranches = { service.vcsBranches() },
            fetchCommits = { limit, cursor -> service.vcsCommits(limit, cursor) },
            background = { block -> ApplicationManager.getApplication().executeOnPooledThread(block) },
            main = { block -> ApplicationManager.getApplication().invokeLater(block) },
            isDisposed = isDisposed,
            onChanged = onChanged,
        )
    }
}
