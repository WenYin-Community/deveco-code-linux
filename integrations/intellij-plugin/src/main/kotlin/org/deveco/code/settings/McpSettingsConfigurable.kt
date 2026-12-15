package org.deveco.code.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.settings.mcp.McpAuthCoordinator
import org.deveco.code.settings.mcp.McpConfigDialog
import org.deveco.code.settings.mcp.McpRow
import org.deveco.code.settings.mcp.McpServerListPanel
import org.deveco.code.settings.mcp.McpSettingsState
import org.deveco.code.settings.mcp.McpToolDetailPanel
import java.awt.BorderLayout
import java.awt.Dimension
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/**
 * Settings page "AI > MCP 服务", design doc §13: search bar on top, server
 * list left (240px), tool detail right (374px). Mixed effective mode (v1.9):
 * dialog operations (add/edit/delete/retry) apply immediately; the server
 * enable checkbox is staged and submitted by Apply/OK; Cancel drops the
 * staged intent only. Polls GET /mcp/detail every 2s while visible and
 * keeps selection state and pending intents across reloads.
 */
class McpSettingsConfigurable(private val project: Project) : Configurable {

    private val log = Logger.getInstance(McpSettingsConfigurable::class.java)
    private val service = project.getService(AcpClientService::class.java)

    private val state = McpSettingsState()
    private val searchField = SearchTextField(false)

    /** FR-8 OAuth flow (auto + waiting/cancel + manual fallback); page-owned via
     *  this coordinator so the configurable stays within the C4 file budget.
     *  isActive binds its EDT callbacks to the open page: after
     *  disposeUIResources its dialogs and refreshes are dropped, while a flow
     *  still in flight keeps running on the backend. */
    private val authCoordinator = McpAuthCoordinator(service, { mainPanel != null }, ::canStartAuth) {
        listPanel?.refresh()
        refreshDetailPanel()
        reload()
    }

    /** True once the backend connected at least once; separates the first
     *  connect (spinner) from a later drop (unreachable banner). */
    private var connectedOnce = false

    /** True once the FIRST mcpDetail fetch completed successfully. Until then
     *  the whole page shows the "loading" state — the backend can be already
     *  connected (the chat session uses it) while its MCP data is still being
     *  fetched, and that gap must NOT render as "暂无工具/去添加". */
    private var dataLoadedOnce = false
    private var unreachable = false
    private var loadError: String? = null
    private var selectedName: String? = null

    private var listPanel: McpServerListPanel? = null
    private var toolPanel: McpToolDetailPanel? = null
    private var mainPanel: JPanel? = null
    private var polling: Alarm? = null
    private val pollParent = Disposer.newDisposable("mcpSettingsPolling")

    override fun getDisplayName(): String = MyMessageBundle.message("settings.mcp.displayName")

    override fun createComponent(): JComponent {
        val panel = JPanel(BorderLayout())
        mainPanel = panel

        searchField.textEditor.emptyText.text = MyMessageBundle.message("settings.mcp.search")
        searchField.text = ""
        searchField.textEditor.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                listPanel?.refresh()
                refreshDetailPanel()
            }
        })

        toolPanel = McpToolDetailPanel(
            onCheckConfig = { selectedName?.let { openEditDialog(it) } },
            onReconnect = { selectedName?.let { retry(it) } },
            onAdd = { openAddDialog() },
            onAuthenticate = { selectedName?.let { authenticate(it) } },
            onCancelAuthenticate = { selectedName?.let { authCoordinator.cancel(it) } },
        )
        // Opening state, model-page pattern: the constructor's "no selection"
        // placeholder would flash before the first reload lands — show the
        // blank loading area from the very first frame instead.
        toolPanel?.showPanelLoading()
        listPanel = McpServerListPanel(listCallbacks)

        val north = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            add(searchField)
            // UCD: 14px between the search field and the list below.
            add(javax.swing.Box.createVerticalStrut(14))
        }
        panel.add(north, BorderLayout.NORTH)

        val center = JPanel(BorderLayout())
        val content = JPanel(BorderLayout())
        listPanel?.component?.let { list ->
            content.add(list, BorderLayout.WEST)
            list.maximumSize = Dimension(240, Int.MAX_VALUE)
        }
        toolPanel?.component?.let { content.add(it, BorderLayout.CENTER) }
        center.add(content, BorderLayout.CENTER)
        // UCD: 8px above only — the dialog's button-bar gap provides the
        // spacing below, so a bottom margin would double it.
        val riskHint = JBLabel(MyMessageBundle.message("settings.mcp.riskHint")).apply {
            foreground = JBColor(0x6F737A, 0x6F737A)
            border = JBUI.Borders.empty(8, 0, 0, 0)
        }
        center.add(riskHint, BorderLayout.SOUTH)
        panel.add(center, BorderLayout.CENTER)

        reload()
        startPolling()
        return panel
    }

    // ---- Configurable contract ----

    override fun isModified(): Boolean = state.serverChanges().isNotEmpty()

    // Model-page apply pattern: one submit in flight at a time. While one
    // runs, the page inputs are gated by setBusyUi and a re-click on the
    // dialog's own Apply/OK is dropped — OK during a flight closes the page
    // and lets the batch finish in the background.
    private val applyInFlight = AtomicBoolean(false)
    private var applyBusy = false

    override fun apply() {
        val serverOps = state.serverChanges()
        if (serverOps.isEmpty()) return
        if (!applyInFlight.compareAndSet(false, true)) return
        applyBusy = true
        setBusyUi(true)
        // EDT-confined snapshot for the pooled batch: each toggle's HTTP
        // timeout comes from the already-loaded entry config (masked is fine —
        // only the numeric timeout is read), so a batch of N toggles costs no
        // extra reveal=1 detail round-trip per server.
        val entryConfigs = serverOps.associate { (name, _) ->
            name to state.detail.firstOrNull { it.name == name }?.config
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val failures = mutableListOf<String>()
            for ((name, target) in serverOps) {
                runCatching { service.setMcpEnabled(name, target, entryConfigs[name]) }
                    .onFailure { failures.add("$name: ${it.message ?: it.javaClass.simpleName}") }
            }
            // edtRender: runs while the modal Settings dialog is still open,
            // and is dropped if OK/Cancel already disposed the page.
            edtRender {
                // Restore interactivity before anything that could throw, so
                // a failure below cannot leave the page stuck busy.
                applyBusy = false
                setBusyUi(false)
                applyInFlight.set(false)
                if (failures.isEmpty()) {
                    // Flip the page to "not modified" without waiting for the
                    // reload — the reload confirms with backend truth. The
                    // epoch bump stale-marks any reload whose fetch started
                    // before this batch, so its pre-apply snapshot cannot
                    // overwrite the reconciliation. Refresh immediately so
                    // the "pending" tags drop without waiting for the reload.
                    snapshotEpoch++
                    state.markApplied(serverOps)
                    listPanel?.refresh()
                    refreshDetailPanel()
                } else {
                    // Failed rows stay staged for retry while the page is
                    // open; the reload reconciles the succeeded rows.
                    Messages.showErrorDialog(
                        failures.joinToString("\n"),
                        MyMessageBundle.message("settings.mcp.applyErrors"),
                    )
                }
                reload()
            }
        }
    }

    /** Apply busy state: gate the list (selection + checkbox edits) and let
     *  the toolbar grey out via canOperate() — model-page setBusyUi. */
    private fun setBusyUi(busy: Boolean) {
        listPanel?.setBusy(busy)
        listPanel?.updateActions()
    }

    override fun reset() {
        state.stagedServerEnabled.clear()
        reload()
    }

    override fun disposeUIResources() {
        polling?.cancelAllRequests()
        polling = null
        Disposer.dispose(pollParent)
        listPanel = null
        toolPanel = null
        mainPanel = null
        // The guarded edtRender drops any in-flight reload completion once
        // the page is gone, so the one-at-a-time latch is released here —
        // defensive teardown (the page is not reused after dispose today:
        // pollParent is one-shot), nothing is left set either way.
        reloading.set(false)
        reloadPending.set(false)
        // Same defensive disposal for the auth flows: isActive (mainPanel !=
        // null) drops their EDT completions after dispose, so their
        // waiting/cancelling bookkeeping is released here. The generation
        // counter stays (see McpAuthFlowState.reset) so a pre-dispose
        // completion can never collide with a later flow's stamp. The
        // coordinator still needs no Disposable registration: an in-flight
        // flow keeps running server-side so its credentials land.
        authCoordinator.reset()
    }

    /**
     * Pooled→EDT handoff, model-page edtRender pattern. The Settings dialog
     * is modal: a plain invokeLater from a pooled thread queues in a
     * non-modal state and only runs after the dialog closes (the page would
     * sit in "loading" until then, and error popups would appear after the
     * user already moved on). ModalityState.any() lets the block run while
     * the dialog is open; the mainPanel double-check drops callbacks that
     * raced the page being closed so a disposed page never pops dialogs.
     */
    private fun edtRender(block: () -> Unit) {
        if (mainPanel == null) return
        ApplicationManager.getApplication().invokeLater({
            if (mainPanel == null) return@invokeLater
            block()
        }, ModalityState.any())
    }

    // ---- Data ----

    private fun buildRows(): List<McpRow> = state.buildRows(searchField.text.trim())

    private fun findRow(name: String): McpRow? = buildRows().firstOrNull { it.name == name }

    private fun selectedRow(): McpRow? = selectedName?.let { findRow(it) }

    // ---- Reload + polling (§13.3) ----

    // One reload in flight at a time: the 2s poll would otherwise stack
    // requests onto a busy backend (instance bootstrap on first request after
    // a backend restart) and harvest a herd of HTTP 499s. Reloads arriving
    // while one is in flight coalesce into a single follow-up instead of being
    // dropped, so a user-triggered refresh after add/edit/delete is never lost.
    private val reloading = AtomicBoolean(false)
    private val reloadPending = AtomicBoolean(false)

    /** Bumped every time an Apply batch lands on the backend. A reload whose
     *  fetch started before the bump carries a pre-apply snapshot; applying
     *  it would flip originalEnabled back and re-mark the page "modified"
     *  right after markApplied reconciled it. Stale completions are dropped
     *  and refetched instead. */
    private var snapshotEpoch = 0

    private fun reload() {
        if (!reloading.compareAndSet(false, true)) {
            reloadPending.set(true)
            return
        }
        reloadPending.set(false)
        val epoch = snapshotEpoch
        ApplicationManager.getApplication().executeOnPooledThread {
            val connected = service.isConnected()
            var loaded: List<DevEcoHttpApi.McpServerDetail>? = null
            var error: String? = null
            if (connected) {
                try {
                    loaded = service.mcpDetail()
                } catch (e: Exception) {
                    // Surface the real failure (e.g. HTTP 404 from a backend
                    // without the MCP endpoints) instead of the misleading
                    // "backend not connected" banner.
                    log.warn("MCP detail fetch failed", e)
                    error = e.message ?: e.javaClass.simpleName
                }
            }
            // edtRender (ModalityState.any): the reload completion MUST run while
            // the Settings dialog is open — a plain invokeLater from this pooled
            // thread uses ModalityState.nonModal(), which is permanently queued
            // once the auth coordinator's error dialog has opened (diagnostic
            // logs: "MCP detail loaded" stops entirely after the first auth
            // failure). Every downstream symptom — the connected status never
            // appearing in the row, the 2-second poll going dead, the deleted
            // server lingering — traces back to this single blocked callback.
            edtRender {
                reloading.set(false)
                if (epoch != snapshotEpoch) {
                    // A backend mutation (Apply) landed while this fetch was
                    // in flight: the snapshot predates it — drop it and fetch
                    // a fresh one instead of clobbering the applied state.
                    if (reloadPending.compareAndSet(true, false)) reload()
                    return@edtRender
                }
                unreachable = !connected
                if (connected) connectedOnce = true
                if (loaded != null) dataLoadedOnce = true
                loadError = if (loaded != null) null else error
                loaded?.let { state.applyDetail(it) }
                // A fresh detail round owns the tool-fetch retry cadence:
                // failed tool fetches get one new attempt per poll, never an
                // instant completion-triggered retry ring.
                toolFetchFailed.clear()
                listPanel?.refresh()
                refreshDetailPanel()
                if (reloadPending.compareAndSet(true, false)) reload()
            }
        }
    }

    private fun startPolling() {
        val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, pollParent)
        polling = alarm
        schedulePoll()
    }

    private fun schedulePoll() {
        polling?.addRequest({
            if (mainPanel?.isShowing == true) reload()
            schedulePoll()
        }, POLL_INTERVAL_MS)
    }

    // ---- Right panel state (FR-7 four states) ----

    /**
     * Initial loading state, model-page pattern: the FIRST mcpDetail fetch
     * has not completed yet (backend still connecting OR already connected
     * but its MCP data still being fetched). Until then the whole page shows
     * "MCP服务加载中..." — a backend connected-but-fetching must NOT render
     * as the "暂无工具/去添加" empty state. A failed fetch shows the error
     * instead (dataLoadedOnce stays false, the poll retries).
     */
    private fun isInitialLoading(): Boolean = !dataLoadedOnce && loadError == null

    private fun refreshDetailPanel() {
        val tools = toolPanel ?: return
        if (isInitialLoading()) {
            tools.showPanelLoading()
            return
        }
        if (unreachable) {
            // Only a backend that was connected before and then dropped shows
            // the unreachable banner (a never-connected one is still loading).
            if (connectedOnce) tools.showUnreachable() else tools.showPanelLoading()
            return
        }
        loadError?.let {
            tools.showLoadError(it)
            return
        }
        if (state.globalRows().isEmpty()) {
            // UCD: no servers at all — two-line "暂无工具 / 去添加" on both sides.
            tools.showEmptyAdd()
            return
        }
        val row = selectedRow()
        if (row == null) {
            tools.showNoSelection()
            return
        }
        when {
            row.connecting -> tools.showConnecting()

            authCoordinator.isAuthenticating(row.name) -> tools.showAuthenticating()

            // v1.12: an overridden row's actions are disabled — the marker
            // text replaces the failed-state links (auth/config/retry) so
            // nothing looks clickable behind the project-level override.
            row.overridden && row.failedLike -> tools.showOverridden(row.statusError)

            row.needsAuth -> tools.showNeedsAuth(row.statusError)

            row.needsClientRegistration -> tools.showNeedsClientRegistration(row.statusError)

            !row.enabled -> tools.showNotEnabled()

            row.connected -> showToolsFor(row.name)

            row.failedLike -> tools.showFailed(row.statusError)

            else -> tools.showConnecting()
        }
    }

    /** In-flight /tools fetches (EDT-confined): the 2s poll, the search box
     *  and the selection listener all funnel into showToolsFor, which must
     *  never stack two requests for the same server. */
    private val fetchingTools = mutableSetOf<String>()

    /** Servers whose last /tools fetch failed; blocks a new attempt until the
     *  next detail reload clears it, so a failing endpoint is retried at the
     *  2s poll cadence instead of an instant completion-triggered ring. */
    private val toolFetchFailed = mutableSetOf<String>()

    private fun showToolsFor(name: String) {
        val tools = toolPanel ?: return
        val cached = state.toolCache[name]
        if (cached == null) {
            if (name !in fetchingTools && name !in toolFetchFailed) fetchTools(name)
            if (name in toolFetchFailed) tools.showToolsLoadError() else tools.showConnecting()
            return
        }
        val query = searchField.text.trim()
        val filtered = if (query.isEmpty()) {
            cached.tools
        } else {
            cached.tools.filter { it.name.contains(query, true) || it.description.contains(query, true) }
        }
        if (query.isNotEmpty() && filtered.isEmpty()) {
            // Every tool was filtered out by the search — distinct from the
            // server genuinely having no tools.
            tools.showNoMatch()
            return
        }
        val filteredResponse = DevEcoHttpApi.McpToolsResponse(
            name = cached.name,
            status = cached.status,
            statusError = cached.statusError,
            tools = filtered,
        )
        tools.showTools(
            serverName = name,
            tools = filteredResponse,
        )
    }

    private fun fetchTools(name: String) {
        fetchingTools.add(name)
        ApplicationManager.getApplication().executeOnPooledThread {
            val fetched = if (service.isConnected()) {
                runCatching { service.mcpTools(name) }.getOrNull()
            } else {
                null
            }
            edtRender {
                fetchingTools.remove(name)
                if (fetched != null) {
                    state.toolCache[name] = fetched
                    // Tool-count rows need a repaint (§13.4).
                    listPanel?.refresh()
                } else {
                    toolFetchFailed.add(name)
                }
                refreshDetailPanel()
            }
        }
    }

    // ---- List panel callbacks ----

    private val listCallbacks = object : McpServerListPanel.Callbacks {
        override fun onAdd() = openAddDialog()
        override fun onEdit(name: String) = openEditDialog(name)
        override fun onDelete(name: String) = deleteServer(name)
        override fun onRetry(name: String) = retry(name)
        override fun onToggleStagedEnabled(name: String, enabled: Boolean) =
            this@McpSettingsConfigurable.onToggleStagedEnabled(name, enabled)
        override fun onSelectionChanged(name: String?) {
            selectedName = name
            refreshDetailPanel()
        }
        override fun onAddFromEmptyState() = openAddDialog()
        override fun listRows(): List<McpRow> = buildRows()
        override fun emptyStateMessage(): String? {
            if (isInitialLoading()) {
                // First mcpDetail fetch in flight — "MCP服务加载中..." in the
                // list area (model-page pattern), NOT the empty state.
                return MyMessageBundle.message("settings.mcp.panel.loading")
            }
            if (unreachable && connectedOnce) {
                return MyMessageBundle.message("settings.mcp.backend.unreachable")
            }
            loadError?.let { return MyMessageBundle.message("settings.mcp.loadError", it) }
            if (state.globalRows().isNotEmpty() && buildRows().isEmpty()) {
                return MyMessageBundle.message("settings.mcp.empty.noMatch")
            }
            return null
        }
        override fun showEmptyAddPanel(): Boolean =
            !isInitialLoading() && !unreachable && loadError == null && state.globalRows().isEmpty()

        // Toolbar gating: the Add/Edit/Delete/Retry actions stay disabled
        // until the first detail round has actually landed (and after a load
        // error) — with no detail yet, the add dialog's duplicate check would
        // run against an EMPTY name set and an upsert could silently
        // overwrite an existing entry.
        override fun canOperate(): Boolean = !unreachable && !applyBusy && dataLoadedOnce && loadError == null
        override fun hasPendingIntent(name: String): Boolean = state.hasPendingIntent(name)
    }

    private fun onToggleStagedEnabled(name: String, enabled: Boolean) {
        state.stagedServerEnabled[name] = enabled
        listPanel?.refresh()
    }

    // ---- Immediate dialog operations (v1.9) ----

    private fun openAddDialog() {
        // Entry-level backstop for the toolbar gating above (the empty-state
        // "Add" link bypasses canOperate): never open the dialog on an empty
        // detail snapshot or while an Apply batch is in flight — the
        // duplicate check would see no existing names, and the save would
        // race the batch on the backend.
        if (applyBusy || !dataLoadedOnce || loadError != null) return
        val names = state.detail.map { it.name }.toSet()
        val projectNames = state.detail.filter { it.scope == "project" }.map { it.name }.toSet()
        val dialog = McpConfigDialog(project, null, null, names, projectNames)
        if (dialog.showAndGet()) {
            dialog.result?.let { log.info("MCP server added: ${it.name}") }
            state.toolCache.clear()
            reload()
        }
    }

    private fun openEditDialog(name: String) {
        // applyBusy gate: the failed-state "检查配置" link bypasses the list's
        // setBusy gating, but the dialog's reveal+PUT must not race a running
        // Apply batch (up to 300s) on the same backend.
        if (applyBusy) return
        val row = findRow(name)
        if (row == null || row.overridden) return
        // Edit prefill reads the file live with reveal=1 (FR-4).
        ApplicationManager.getApplication().executeOnPooledThread {
            val revealed = if (service.isConnected()) {
                runCatching { service.mcpDetail(reveal = true) }.getOrNull().orEmpty()
            } else {
                emptyList()
            }
            edtRender {
                val entry = revealed.firstOrNull { it.name == name } ?: return@edtRender
                val names = state.detail.map { it.name }.toSet() - name
                val projectNames = state.detail.filter { it.scope == "project" && it.name != name }
                    .map { it.name }.toSet()
                val dialog = McpConfigDialog(project, name, entry.config, names, projectNames)
                if (dialog.showAndGet()) {
                    if (dialog.result?.name != name) {
                        // Rename = PUT + DELETE already done by the dialog; reset
                        // the server staging for the old name (§15).
                        state.stagedServerEnabled.remove(name)
                    }
                    state.toolCache.remove(name)
                    reload()
                }
            }
        }
    }

    private fun deleteServer(name: String) {
        val row = findRow(name)
        if (row == null || row.overridden) return
        val confirmed = Messages.showYesNoDialog(
            MyMessageBundle.message("settings.mcp.delete.message", name),
            MyMessageBundle.message("settings.mcp.delete.title"),
            Messages.getQuestionIcon(),
        )
        if (confirmed != Messages.YES) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val deleted = runCatching { service.deleteMcp(name) }
            // edtRender (ModalityState.any): the Settings dialog is modal, so a
            // plain invokeLater from this pooled thread would queue behind it —
            // the reload would only run after the page closed and the deleted
            // row would linger on screen until then.
            edtRender {
                log.info("MCP server delete finished: name=$name success=${deleted.isSuccess}")
                if (deleted.isSuccess) {
                    // Deleting the row drops all its pending intents (§5).
                    state.stagedServerEnabled.remove(name)
                    state.toolCache.remove(name)
                    if (selectedName == name) selectedName = null
                } else {
                    log.warn("MCP server delete failed for $name", deleted.exceptionOrNull())
                    Messages.showErrorDialog(
                        deleted.exceptionOrNull()?.message ?: "failed",
                        MyMessageBundle.message("settings.mcp.delete.title"),
                    )
                }
                reload()
            }
        }
    }

    private fun retry(name: String) {
        // applyBusy gate: the failed-state "重新连接" link bypasses the list's
        // setBusy gating and must not run a connect alongside an Apply batch.
        if (applyBusy) return
        val row = findRow(name) ?: return
        if (row.overridden || row.connecting) return
        state.connecting.add(name)
        listPanel?.refresh()
        refreshDetailPanel()
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { service.reconnectMcp(name) }
                .onFailure {
                    log.warn("MCP server reconnect failed for $name", it)
                    edtRender {
                        Messages.showErrorDialog(
                            it.message ?: it.javaClass.simpleName,
                            MyMessageBundle.message("settings.mcp.error.title"),
                        )
                    }
                }
            // edtRender: same modal-Settings reason as deleteServer — the
            // completion must refresh the page while it is still open.
            edtRender {
                state.connecting.remove(name)
                state.toolCache.remove(name)
                reload()
            }
        }
    }

    /** FR-8 auto flow entry: the same row gates as edit/retry — auth on an
     *  overridden row would act on the effective project-level entry behind
     *  the page's back (v1.12), and a click during an Apply batch must not
     *  start a second backend flow alongside it. The click also drops the
     *  cached tool list: an auth result must re-fetch it (Appendix B #26 —
     *  token expiry means a stale entry from the pre-auth connection).
     *  The coordinator re-validates via [canStartAuth] at real flow start —
     *  the manual fallback and the empty-URL rerun fire minutes after this
     *  click, when this gate result is stale. */
    private fun authenticate(name: String) {
        if (applyBusy) return
        val row = findRow(name)
        if (row == null || row.overridden) return
        state.toolCache.remove(name)
        authCoordinator.start(name)
    }

    /** The gate the coordinator re-checks at the moment a flow really
     *  begins (manual fallback dialog, empty-URL auto rerun): an Apply batch
     *  may have started while the flow's origin click was waiting, and a
     *  same-name project override may have appeared — the origin click's
     *  result is stale by then (review round 3). */
    private fun canStartAuth(name: String): Boolean {
        if (applyBusy) return false
        val row = findRow(name)
        return row != null && !row.overridden
    }

    companion object {
        private const val POLL_INTERVAL_MS = 2000
    }
}
