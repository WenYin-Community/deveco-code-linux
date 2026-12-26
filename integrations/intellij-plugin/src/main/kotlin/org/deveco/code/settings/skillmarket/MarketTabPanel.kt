package org.deveco.code.settings.skillmarket

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.Alarm
import com.intellij.util.messages.MessageBusConnection
import org.deveco.code.MyMessageBundle
import org.deveco.code.skill.market.MarketBusyOp
import org.deveco.code.skill.market.MarketPage
import org.deveco.code.skill.market.MarketQuery
import org.deveco.code.skill.market.MarketSkill
import org.deveco.code.skill.market.MarketSkillItem
import org.deveco.code.skill.market.MarketTagFilter
import org.deveco.code.skill.market.PendingMeta
import org.deveco.code.skill.market.SKILL_MARKET_TOPIC
import org.deveco.code.skill.market.SkillMarketAutoUpdater
import org.deveco.code.skill.market.SkillMarketConfig
import org.deveco.code.skill.market.SkillMarketListener
import org.deveco.code.skill.market.SkillMarketManager
import org.deveco.code.skill.market.SkillMarketPendingStore
import org.deveco.code.skill.market.SkillMarketSettings
import org.deveco.code.skill.market.SkillMarketStatus
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridBagLayout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Notifies the settings page when a market op changed the installed skill set. */
internal fun interface MarketUiListener {
    /** A market op changed the installed set — the "My" tab should reload. */
    fun onMarketSkillsChanged()
}

/**
 * Marketplace tab container: tag filter row (All/HMOS/DevEco/Updatable with badge) and the
 * 262px list | 1px divider | 331px detail split; epoch-guarded async loading per design §7.
 */
internal class MarketTabPanel(private val project: Project, private val listener: MarketUiListener) :
    JPanel(BorderLayout()) {
    private val log = Logger.getInstance(MarketTabPanel::class.java)

    private val epoch = AtomicInteger(0)
    private val chainBusy = AtomicBoolean(false)
    private val chainPending = AtomicBoolean(false)

    /** Set when a parked request came from a user scroll: the re-fired request keeps its footer. */
    private val chainPendingUser = AtomicBoolean(false)
    private val debounce = Alarm(Alarm.ThreadToUse.SWING_THREAD)

    /** Catalog cache keyed by skill id (insertion-ordered, session-lived per D8). */
    private val cache = LinkedHashMap<String, MarketSkill>()
    private var filter: MarketTagFilter = MarketTagFilter.ALL
    private var keyword: String = ""
    private var hasMore = false
    private var capReached = false
    private var nextPage = 2

    /** A catalog chain is in flight; the empty-state verdict waits for it to clear (EDT-only). */
    private var chainLoading = false

    private var selectedEnName: String? = null

    /** Skills already attempted by the silent auto-update during this catalog load (no retry until the next reload). */
    private val autoUpdateTried = mutableSetOf<String>()

    /**
     * Pending packages as of the last off-EDT refresh; read on the EDT only.
     * The store listing does disk IO and must never run on the EDT.
     */
    @Volatile
    private var pendingSnapshot: List<PendingMeta> = emptyList()

    /** Market-state subscription (a background download / silent apply changed the pending set). */
    private val busConnection: MessageBusConnection = ApplicationManager.getApplication().messageBus.connect()

    private val opRunner = MarketOpRunner(
        { recompute() },
        { listener.onMarketSkillsChanged() },
    ) { pendingSnapshot = SkillMarketPendingStore.list() }

    private val listPanel = MarketSkillListPanel(
        onAction = { item -> requestOp(item) },
        onSelect = { item ->
            selectedEnName = item?.skill?.enName
            if (item == null) detail.showNoSelection() else detail.show(item)
        },
        onLoadNextPage = { requestPage(nextPage, userTriggered = true) },
        onRetry = { reload() },
    )
    private val detail = MarketSkillDetailPanel(
        onInstall = { item -> requestOp(item) },
        onDelete = { item -> requestDelete(item) },
    )
    private val tagRow = MarketTagRow(filter) { selectFilter(it) }

    init {
        val north = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(tagRow, BorderLayout.WEST)
            add(autoUpdateToggle(), BorderLayout.EAST)
        }
        // Left | 1px divider | flexible detail | 20px right margin (UCD).
        val split = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            add(listPanel)
            add(divider())
            add(detail)
            add(Box.createHorizontalStrut(DETAIL_RIGHT_MARGIN))
        }
        add(north, BorderLayout.NORTH)
        add(split, BorderLayout.CENTER)
        listPanel.setEmptyState(null, retryable = false)
        runCatching {
            busConnection.subscribe(SKILL_MARKET_TOPIC, SkillMarketListener { refreshStatusesOnly() })
        }.onFailure { log.warn("Skill market change subscription failed", it) }
    }

    /** First entry into the tab (session cache per D8: no reload on re-entry). */
    fun onTabShown() {
        if (chainBusy.get() || cache.isNotEmpty()) return
        reload()
    }

    /** Debounced search entry; the search field itself lives on the tab header row. */
    fun onSearchChanged(text: String) {
        keyword = text.trim()
        debounce.cancelAllRequests()
        debounce.addRequest({ reload() }, SEARCH_DEBOUNCE_MS)
    }

    /** External change ("My"-tab Apply deleted skills): local recompute, no requests. */
    fun refreshStatusesOnly() {
        ApplicationManager.getApplication().executeOnPooledThread {
            SkillMarketManager.refreshLocalState(project)
            pendingSnapshot = SkillMarketPendingStore.list()
            edtRender { recompute() }
        }
    }

    fun dispose() {
        epoch.incrementAndGet()
        debounce.cancelAllRequests()
        debounce.dispose()
        runCatching { busConnection.disconnect() }
    }

    private fun selectFilter(next: MarketTagFilter) {
        if (filter == next) return
        filter = next
        reload()
    }

    // ---- catalog loading ----

    private fun reload() {
        debounce.cancelAllRequests()
        epoch.incrementAndGet()
        cache.clear()
        hasMore = false
        capReached = false
        nextPage = 2
        selectedEnName = null
        autoUpdateTried.clear()
        // Keep the detail's current content during the reload: when the new view
        // still contains the selection, the signature guard makes re-showing it a
        // no-op — no placeholder flash between content and content.
        listPanel.setEmptyState(null, retryable = false)
        listPanel.render(emptyList(), loadingMore = false, footerMessage = null)
        requestPage(1)
    }

    private fun requestPage(page: Int, userTriggered: Boolean = false) {
        if (page < 1 || (page > 1 && !hasMore)) return
        if (!chainBusy.compareAndSet(false, true)) {
            chainPending.set(true)
            if (userTriggered) chainPendingUser.set(true)
            return
        }
        chainPending.set(false)
        chainPendingUser.set(false)
        chainLoading = true
        val stamp = epoch.get()
        if (page > 1) {
            // §5.9: the footer belongs to a USER-scrolled append under existing cards.
            val current = buildItems()
            listPanel.render(
                current,
                loadingMore = footerLoadingVisible(userTriggered, current.isEmpty()),
                footerMessage = null,
            )
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                SkillMarketManager.refreshLocalState(project)
                pendingSnapshot = SkillMarketPendingStore.list()
                val result = SkillMarketManager.loadCatalog(MarketQuery(keyword, filter, page))
                edtRender { renderPage(stamp, page, result) }
            } catch (e: Exception) {
                log.warn("Skill marketplace catalog load failed (page $page)", e)
                edtRender { renderPageFailure(stamp, e) }
            } finally {
                chainBusy.set(false)
                refireParked()
            }
        }
    }

    /** Successful-page render (EDT): merge the cache, walk the chain, re-render. */
    private fun renderPage(stamp: Int, page: Int, result: MarketPage) {
        if (stamp != epoch.get()) return
        for (skill in result.skills) cache.putIfAbsent(skill.id, skill)
        hasMore = result.hasMore
        chainLoading = result.hasMore
        if (page >= nextPage) nextPage = page + 1
        if (page >= SkillMarketConfig.MAX_PAGES_PER_TAG && result.hasMore) capReached = true
        recompute()
        if (result.hasMore) requestPage(page + 1)
    }

    /** Failed-page render (EDT); a single page failure keeps the already-loaded cards. */
    private fun renderPageFailure(stamp: Int, error: Exception) {
        if (stamp != epoch.get()) return
        chainLoading = false
        val errorKey = if (error is SkillMarketManager.SkillMarketTagUnavailableException) {
            "skill.market.error.tagUnavailable"
        } else {
            "skill.market.error.network"
        }
        val current = buildItems()
        if (current.isEmpty()) {
            listPanel.setEmptyState(MyMessageBundle.message(errorKey), retryable = true)
        } else {
            listPanel.render(
                current,
                loadingMore = false,
                footerMessage = MyMessageBundle.message("skill.market.list.loadMoreFailed"),
            )
        }
    }

    /** Re-fires a parked request against the CURRENT state; reads run on the EDT. */
    private fun refireParked() {
        if (!chainPending.compareAndSet(true, false)) return
        val pendingUserTriggered = chainPendingUser.get()
        chainPendingUser.set(false)
        edtRender { requestPage(if (cache.isEmpty()) 1 else nextPage, pendingUserTriggered) }
    }

    // ---- rendering (EDT only) ----

    private fun recompute() {
        val items = buildItems()
        if (items.isEmpty()) {
            // Null message = keep "loading": the empty verdict waits for the chain to settle.
            val messageKey = emptyStateMessageKey(filter, chainLoading)
            listPanel.setEmptyState(messageKey?.let { MyMessageBundle.message(it) }, retryable = false)
            // The selection path no longer emits onSelect(null): render the
            // placeholder here, when the view genuinely has no rows.
            detail.showNoSelection()
        }
        val footerMessage = if (capReached && !hasMore) MyMessageBundle.message("skill.market.list.loadedAll") else null
        listPanel.render(items, loadingMore = false, footerMessage = footerMessage)
        // Default selection: the first card of the current view (render clears it).
        if (selectedEnName == null && items.isNotEmpty()) selectedEnName = items.first().skill.enName
        listPanel.restoreSelection(selectedEnName)
        tagRow.setUpdatable(visibleUpdatable())
        maybeAutoUpdate()
    }

    private fun buildItems(): List<MarketSkillItem> {
        // Built-ins never render in any view: a card whose only outcome is a denied click is a dead end.
        val skills = visibleMarketSkills(cache.values, filter, ::statusOf, SkillMarketManager::isBuiltinSkill)
        return skills.map { MarketSkillItem(it, statusOf(it), opRunner.busyOp(it.enName)) }
    }

    /** The badge answers "anything updatable in the VISIBLE catalog". */
    private fun visibleUpdatable(): Boolean = cache.values.any {
        !SkillMarketManager.isBuiltinSkill(it.enName) && statusOf(it) == SkillMarketStatus.UPDATABLE
    }

    private fun statusOf(skill: MarketSkill): SkillMarketStatus =
        SkillMarketManager.statusOf(skill.enName, skill.latestVersion)

    private fun divider(): JComponent = JPanel().apply {
        isOpaque = true
        background = JBColor.border()
        maximumSize = Dimension(1, Int.MAX_VALUE)
        preferredSize = Dimension(1, 8)
    }

    /** The auto-update switch (default on): newer versions install silently in the background. */
    private fun autoUpdateToggle(): JComponent = JPanel(GridBagLayout()).apply {
        isOpaque = false
        // Same 20px right margin as the search field: both right edges sit on one line.
        border = javax.swing.BorderFactory.createEmptyBorder(0, 0, 0, DETAIL_RIGHT_MARGIN)
        val toggle = JBCheckBox(MyMessageBundle.message("skill.market.auto.update")).apply {
            isSelected = SkillMarketSettings.getInstance().autoUpdate
            isOpaque = false
            addActionListener {
                SkillMarketSettings.getInstance().autoUpdate = isSelected
                // Re-arming link E goes through the pooled refresh: the recompute
                // walks the queue with a fresh pending snapshot, not an EDT read.
                if (isSelected) refreshStatusesOnly()
            }
        }
        add(toggle)
    }

    /**
     * Link E (toggle on, catalog converged): pending packages first — installing
     * them is local and instant — then the first updatable skill installs.
     */
    private fun maybeAutoUpdate() {
        if (!SkillMarketSettings.getInstance().autoUpdate) return
        if (chainLoading || opRunner.hasOps()) return
        val pending = nextPendingToAutoConsume(pendingSnapshot, autoUpdateTried)
        if (pending != null) {
            // A background download holding the op would only return IN_PROGRESS here.
            if (SkillMarketManager.isRunningOp(pending.enName) ||
                SkillMarketAutoUpdater.isDownloading(pending.enName)
            ) {
                return
            }
            // One attempt per reload: a failed pending retries only after a reload or
            // an explicit user action — never from its own completion callback.
            autoUpdateTried.add(pending.enName)
            opRunner.run(pending.enName, MarketBusyOp.UPDATE, silent = true) {
                SkillMarketManager.installPending(project, pending)
            }
            return
        }
        val next =
            autoUpdateCandidate(cache.values, { statusOf(it) }, autoUpdateTried) {
                SkillMarketManager.isBuiltinSkill(it)
            }
                ?: return
        autoUpdateTried.add(next.enName)
        opRunner.run(next.enName, MarketBusyOp.UPDATE, silent = true) {
            SkillMarketManager.installOrUpdate(project, next)
        }
    }

    /** Pooled→EDT handoff with the modal-Settings ModalityState rule. */
    private fun edtRender(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(block, ModalityState.any())
    }

    // ---- operations ----

    private fun requestOp(item: MarketSkillItem) {
        if (item.busy) return
        // A hidden background download holding the op must not surface as an "in progress" ERROR.
        if (SkillMarketAutoUpdater.isDownloading(item.skill.enName)) {
            Messages.showMessageDialog(
                MyMessageBundle.message("skill.market.auto.download.hint"),
                MyMessageBundle.message("skill.market.state.error.title"),
                Messages.getInformationIcon(),
            )
            return
        }
        if (SkillMarketManager.isBuiltinSkill(item.skill.enName)) {
            // deveco-cli parity: built-ins are CLI-managed — never touched from the marketplace.
            Messages.showErrorDialog(
                MyMessageBundle.message("skill.market.error.builtin", item.skill.name),
                MyMessageBundle.message("skill.market.state.error.title"),
            )
            return
        }
        if (item.status == SkillMarketStatus.INSTALLABLE && SkillMarketManager.hasInstalledDir(item.skill.enName)) {
            // Unmanaged same-name skill on disk: confirm before overwriting.
            val confirmed = Messages.showYesNoDialog(
                MyMessageBundle.message("skill.market.confirm.overwrite.message", item.skill.name),
                MyMessageBundle.message("skill.market.confirm.overwrite.title"),
                Messages.getQuestionIcon(),
            )
            if (confirmed != Messages.YES) return
        }
        val kind = if (item.status == SkillMarketStatus.UPDATABLE) MarketBusyOp.UPDATE else MarketBusyOp.INSTALL
        opRunner.run(item.skill.enName, kind) { SkillMarketManager.installOrUpdate(project, item.skill) }
    }

    private fun requestDelete(item: MarketSkillItem) {
        if (item.busy) return
        // A market op in flight (update or background download) re-creates the
        // directory mid-delete; the delete must wait for it to finish.
        if (SkillMarketManager.isRunningOp(item.skill.enName)) {
            Messages.showMessageDialog(
                MyMessageBundle.message("skill.market.delete.busy.hint"),
                MyMessageBundle.message("skill.market.state.error.title"),
                Messages.getInformationIcon(),
            )
            return
        }
        val confirmed = Messages.showYesNoDialog(
            MyMessageBundle.message("skill.market.confirm.delete.message", item.skill.name),
            MyMessageBundle.message("skill.market.confirm.delete.title"),
            Messages.getQuestionIcon(),
        )
        if (confirmed != Messages.YES) return
        opRunner.run(item.skill.enName, MarketBusyOp.DELETE) {
            SkillMarketManager.removeSkill(project, item.skill.enName)
        }
    }

    companion object {
        private const val SEARCH_DEBOUNCE_MS = 300
        private const val DETAIL_RIGHT_MARGIN = 20

        /** §5.9 footer rule: the "loading more" line shows only for a user-scrolled append under existing cards. */
        internal fun footerLoadingVisible(userTriggered: Boolean, itemsEmpty: Boolean): Boolean =
            userTriggered && !itemsEmpty

        /**
         * Auto-consume candidate: the first pending NOT yet attempted this load —
         * a failed install keeps the package but never re-enters this selection
         * until a reload (or an explicit user action) clears the tried set.
         */
        internal fun nextPendingToAutoConsume(pendings: List<PendingMeta>, tried: Set<String>): PendingMeta? =
            pendings.firstOrNull { it.enName !in tried }

        /** Auto-update candidate: the first updatable, non-builtin, untried skill of the converged cache. */
        internal fun autoUpdateCandidate(
            skills: Collection<MarketSkill>,
            statusOf: (MarketSkill) -> SkillMarketStatus,
            tried: Set<String>,
            isBuiltin: (String) -> Boolean,
        ): MarketSkill? = skills.firstOrNull {
            it.enName !in tried && !isBuiltin(it.enName) && statusOf(it) == SkillMarketStatus.UPDATABLE
        }

        /**
         * Visible skills for a view: built-ins are removed BEFORE the filter applies,
         * so every visible card is actionable.
         */
        internal fun visibleMarketSkills(
            skills: Collection<MarketSkill>,
            filter: MarketTagFilter,
            statusOf: (MarketSkill) -> SkillMarketStatus,
            isBuiltin: (String) -> Boolean,
        ): List<MarketSkill> {
            val base = skills.filter { !isBuiltin(it.enName) }
            return when (filter) {
                MarketTagFilter.UPDATABLE -> base.filter { statusOf(it) == SkillMarketStatus.UPDATABLE }
                else -> base
            }
        }

        /** Empty-state verdict for a list with no rows: null = keep "loading" (the chain is converging). */
        internal fun emptyStateMessageKey(filter: MarketTagFilter, chainLoading: Boolean): String? = when {
            chainLoading -> null
            filter == MarketTagFilter.UPDATABLE -> "skill.market.list.updatableEmpty"
            else -> "skill.market.list.empty"
        }
    }
}
