package org.deveco.code.settings.skillmarket

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.util.Alarm
import org.deveco.code.MyMessageBundle
import org.deveco.code.skill.market.MarketQuery
import org.deveco.code.skill.market.MarketSkill
import org.deveco.code.skill.market.MarketSkillItem
import org.deveco.code.skill.market.MarketTagFilter
import org.deveco.code.skill.market.SkillMarketConfig
import org.deveco.code.skill.market.SkillMarketManager
import org.deveco.code.skill.market.SkillMarketStatus
import org.deveco.code.skill.market.SkillOpError
import org.deveco.code.skill.market.SkillOpResult
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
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
    private val debounce = Alarm(Alarm.ThreadToUse.SWING_THREAD)

    /** Catalog cache keyed by skill id (insertion-ordered, session-lived per D8). */
    private val cache = LinkedHashMap<String, MarketSkill>()
    private var filter: MarketTagFilter = MarketTagFilter.ALL
    private var keyword: String = ""
    private var hasMore = false
    private var capReached = false
    private var nextPage = 2

    private val inFlight = mutableSetOf<String>()
    private var selectedEnName: String? = null

    private val listPanel = MarketSkillListPanel(
        onAction = { item -> requestOp(item) },
        onSelect = { item ->
            selectedEnName = item?.skill?.enName
            if (item == null) detail.showNoSelection() else detail.show(item)
        },
        onLoadNextPage = { requestPage(nextPage) },
        onRetry = { reload() },
    )
    private val detail = MarketSkillDetailPanel(
        onInstall = { item -> requestOp(item) },
        onDelete = { item -> requestDelete(item) },
    )
    private val tagRow = TagRow()

    init {
        val north = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(tagRow)
        }
        // Left | 1px divider | right — nothing else between them (design §5.1).
        val split = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            add(listPanel)
            add(divider())
            add(detail)
            add(Box.createHorizontalGlue())
        }
        add(north, BorderLayout.NORTH)
        add(split, BorderLayout.CENTER)
        listPanel.setEmptyState(null, retryable = false)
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
            edtRender { recompute() }
        }
    }

    fun dispose() {
        epoch.incrementAndGet()
        debounce.cancelAllRequests()
        debounce.dispose()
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
        listPanel.setEmptyState(null, retryable = false)
        listPanel.render(emptyList(), loadingMore = false, footerMessage = null)
        detail.showNoSelection()
        requestPage(1)
    }

    private fun requestPage(page: Int) {
        if (page < 1 || (page > 1 && !hasMore)) return
        if (!chainBusy.compareAndSet(false, true)) {
            chainPending.set(true)
            return
        }
        chainPending.set(false)
        val stamp = epoch.get()
        if (page > 1) {
            // Appending pages show their in-flight footer (reachable only when the prefetch stopped early).
            listPanel.render(buildItems(), loadingMore = true, footerMessage = null)
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                SkillMarketManager.refreshLocalState(project)
                val result = SkillMarketManager.loadCatalog(MarketQuery(keyword, filter, page))
                edtRender {
                    if (stamp != epoch.get()) return@edtRender
                    for (skill in result.skills) cache.putIfAbsent(skill.id, skill)
                    hasMore = result.hasMore
                    if (page >= nextPage) nextPage = page + 1
                    // Hard per-tag page cap: the tail reports everything loadable has been loaded (§6.3).
                    if (page >= SkillMarketConfig.MAX_PAGES_PER_TAG && result.hasMore) capReached = true
                    recompute()
                    // Bounded background prefetch: keeps walking pages so the
                    // updatable badge converges without scrolling.
                    if (result.hasMore) requestPage(page + 1)
                }
            } catch (e: Exception) {
                log.warn("Skill marketplace catalog load failed (page $page)", e)
                edtRender {
                    if (stamp != epoch.get()) return@edtRender
                    if (cache.isEmpty()) {
                        listPanel.setEmptyState(MyMessageBundle.message("skill.market.error.network"), retryable = true)
                    } else {
                        listPanel.render(
                            buildItems(),
                            loadingMore = false,
                            footerMessage = MyMessageBundle.message("skill.market.list.loadMoreFailed"),
                        )
                    }
                }
            } finally {
                chainBusy.set(false)
                if (chainPending.compareAndSet(true, false)) {
                    edtRender { if (stamp == epoch.get()) requestPage(page) }
                }
            }
        }
    }

    // ---- rendering (EDT only) ----

    private fun recompute() {
        val items = buildItems()
        if (items.isEmpty()) {
            val message = if (filter == MarketTagFilter.UPDATABLE) {
                MyMessageBundle.message("skill.market.list.updatableEmpty")
            } else {
                MyMessageBundle.message("skill.market.list.empty")
            }
            listPanel.setEmptyState(message, retryable = false)
        }
        val footerMessage = if (capReached && !hasMore) MyMessageBundle.message("skill.market.list.loadedAll") else null
        listPanel.render(items, loadingMore = false, footerMessage = footerMessage)
        listPanel.restoreSelection(selectedEnName)
        tagRow.setUpdatable(cache.values.any { statusOf(it) == SkillMarketStatus.UPDATABLE })
    }

    private fun buildItems(): List<MarketSkillItem> {
        val skills = when (filter) {
            MarketTagFilter.UPDATABLE -> cache.values.filter { statusOf(it) == SkillMarketStatus.UPDATABLE }
            else -> cache.values.toList()
        }
        return skills.map { MarketSkillItem(it, statusOf(it), inFlight.contains(it.enName)) }
    }

    private fun statusOf(skill: MarketSkill): SkillMarketStatus =
        SkillMarketManager.statusOf(skill.enName, skill.latestVersion)

    private fun divider(): JComponent = JPanel().apply {
        isOpaque = true
        background = JBColor.border()
        maximumSize = Dimension(1, Int.MAX_VALUE)
        preferredSize = Dimension(1, 8)
    }

    /** Pooled→EDT handoff with the modal-Settings ModalityState rule. */
    private fun edtRender(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(block, ModalityState.any())
    }

    // ---- operations ----

    private fun requestOp(item: MarketSkillItem) {
        if (item.busy) return
        if (SkillMarketManager.isBuiltinSkill(item.skill.enName)) {
            // deveco-cli parity: built-ins are CLI-managed — never installed,
            // overwritten, or deleted from the marketplace.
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
        runOp(item.skill.enName) { SkillMarketManager.installOrUpdate(project, item.skill) }
    }

    private fun requestDelete(item: MarketSkillItem) {
        if (item.busy) return
        val confirmed = Messages.showYesNoDialog(
            MyMessageBundle.message("skill.market.confirm.delete.message", item.skill.name),
            MyMessageBundle.message("skill.market.confirm.delete.title"),
            Messages.getQuestionIcon(),
        )
        if (confirmed != Messages.YES) return
        runOp(item.skill.enName) { SkillMarketManager.removeSkill(project, item.skill.enName) }
    }

    private fun runOp(enName: String, action: () -> SkillOpResult) {
        inFlight.add(enName)
        // A render error here must never swallow the dispatch below — that
        // would stick the busy state with nothing actually running.
        runCatching { recompute() }.onFailure {
            log.warn("Skill card render failed at op start for '$enName'", it)
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            // Watchdog: a stuck op (backend spawn, dead network) must never
            // leave the card busy forever — release the UI after the budget.
            // The manager's runningOps guard still rejects duplicate retries
            // until the underlying thread actually finishes.
            val settled = java.util.concurrent.atomic.AtomicBoolean(false)
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    java.util.concurrent.TimeUnit.SECONDS.sleep(SkillMarketConfig.OP_TIMEOUT_S)
                } catch (_: InterruptedException) {
                }
                if (settled.compareAndSet(false, true)) {
                    log.warn(
                        "Skill marketplace operation timed out for '$enName' after ${SkillMarketConfig.OP_TIMEOUT_S}s",
                    )
                    edtRender {
                        inFlight.remove(enName)
                        recompute()
                        Messages.showErrorDialog(
                            MyMessageBundle.message("skill.market.error.timeout"),
                            MyMessageBundle.message("skill.market.state.error.title"),
                        )
                    }
                }
            }
            val result = try {
                action()
            } catch (e: Exception) {
                log.warn("Skill marketplace operation failed for '$enName'", e)
                SkillOpResult.Failure(enName, SkillOpError.IO, e.message ?: e.javaClass.simpleName)
            }
            if (settled.compareAndSet(false, true)) {
                edtRender {
                    inFlight.remove(enName)
                    recompute()
                    if (result is SkillOpResult.Failure) {
                        Messages.showErrorDialog(
                            opFailureText(result),
                            MyMessageBundle.message("skill.market.state.error.title"),
                        )
                    } else {
                        listener.onMarketSkillsChanged()
                    }
                }
            } else {
                // The watchdog already freed the UI; a late completion still
                // refresh statuses so a slow success is not lost.
                edtRender {
                    recompute()
                    if (result is SkillOpResult.Success) listener.onMarketSkillsChanged()
                }
            }
        }
    }

    private fun opFailureText(failure: SkillOpResult.Failure): String = when (failure.kind) {
        SkillOpError.NETWORK -> MyMessageBundle.message("skill.market.error.network")
        SkillOpError.VERIFY_FAILED -> MyMessageBundle.message("skill.market.error.verify")
        SkillOpError.NAME_MISMATCH -> MyMessageBundle.message("skill.market.error.nameMismatch")
        SkillOpError.INVALID_PACKAGE -> MyMessageBundle.message("skill.market.error.invalidPackage", failure.message)
        SkillOpError.NOT_CONNECTED -> MyMessageBundle.message("skill.market.error.notConnected")
        SkillOpError.DUPLICATE_UNMANAGED -> MyMessageBundle.message("skill.market.error.duplicate")
        SkillOpError.BUILTIN_CONFLICT -> MyMessageBundle.message("skill.market.error.builtin", failure.enName)
        SkillOpError.DELETE_FAILED -> MyMessageBundle.message("skill.market.error.delete")
        SkillOpError.IN_PROGRESS -> MyMessageBundle.message("skill.market.error.inProgress")
        SkillOpError.IO -> MyMessageBundle.message("skill.market.error.io", failure.message)
    }

    // ---- tag filter row ----

    /** Filter chips (single-select); Updatable paints a blue dot when any loaded skill has an update. */
    private inner class TagRow : JPanel(FlowLayout(FlowLayout.LEFT, CHIP_GAP, 0)) {
        private val plainChips = linkedMapOf(
            MarketTagFilter.ALL to chip(MyMessageBundle.message("skill.market.tag.all")),
            MarketTagFilter.HMOS to chip("HMOS"),
            MarketTagFilter.DEVECO to chip("DevEco"),
        )
        private val updatableChip = chip(MyMessageBundle.message("skill.market.tag.updatable"), withBadge = true)

        init {
            isOpaque = false
            border = javax.swing.border.EmptyBorder(0, 0, 8, 0)
            plainChips.forEach { (chipFilter, chip) ->
                add(chip)
                chip.addActionListener { select(chipFilter) }
            }
            add(updatableChip)
            updatableChip.addActionListener { select(MarketTagFilter.UPDATABLE) }
            applySelection()
        }

        fun setUpdatable(hasUpdatable: Boolean) {
            updatableChip.badgeOn = hasUpdatable
            updatableChip.repaint()
        }

        private fun chip(text: String, withBadge: Boolean = false): Chip = Chip(text, withBadge)

        private fun select(next: MarketTagFilter) {
            if (filter == next) return
            filter = next
            applySelection()
            reload()
        }

        private fun applySelection() {
            plainChips.forEach { (chipFilter, chip) -> chip.setMarked(chipFilter == filter) }
            updatableChip.setMarked(filter == MarketTagFilter.UPDATABLE)
        }
    }

    /** Flat 24px toggle chip: 1px rounded border, optional top-right blue badge dot. */
    private inner class Chip(text: String, private val withBadge: Boolean) : JButton(text) {
        var badgeOn = false
        private var markedState = false

        init {
            isOpaque = false
            isFocusPainted = false
            isContentAreaFilled = false
            isBorderPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            margin = java.awt.Insets(0, 0, 0, 0)
            font = font.deriveFont(java.awt.Font.PLAIN, 12f)
            updateVisual()
        }

        fun setMarked(selected: Boolean) {
            markedState = selected
            updateVisual()
        }

        private fun updateVisual() {
            // UCD: text-to-frame padding 4px vertical / 8px horizontal.
            border = TagChipBorder(
                { if (markedState) MarketUi.ACTION_BLUE else MarketUi.CHIP_BORDER },
                java.awt.Insets(4, 8, 4, 8),
            )
            foreground = if (markedState) MarketUi.ACTION_BLUE else MarketUi.CHIP_FOREGROUND
        }

        override fun getPreferredSize(): Dimension {
            val base = super.getPreferredSize()
            return Dimension(base.width, CHIP_HEIGHT)
        }

        override fun paintComponent(g: java.awt.Graphics) {
            super.paintComponent(g)
            if (withBadge && badgeOn) {
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = BADGE_COLOR
                g2.fillOval(width - BADGE_INSET - BADGE_SIZE, 1, BADGE_SIZE, BADGE_SIZE)
            }
        }
    }

    companion object {
        private const val SEARCH_DEBOUNCE_MS = 300
        private const val CHIP_GAP = 5
        private const val CHIP_HEIGHT = 24
        private const val BADGE_SIZE = 6
        private const val BADGE_INSET = 5
        private val BADGE_COLOR = JBColor(Color(0x2476E0), Color(0x5893F5))
    }
}
