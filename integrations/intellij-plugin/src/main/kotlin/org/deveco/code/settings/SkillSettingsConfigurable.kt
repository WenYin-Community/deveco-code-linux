package org.deveco.code.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.ui.Messages
import com.intellij.ui.SearchTextField
import org.deveco.code.MyMessageBundle
import org.deveco.code.settings.skillmarket.MarketTabPanel
import org.deveco.code.settings.skillmarket.MarketUiListener
import org.deveco.code.skill.ImportOutcome
import org.deveco.code.skill.SkillEntry
import org.deveco.code.skill.SkillStore
import org.deveco.code.skill.market.SkillMarketManager
import org.deveco.code.ui.SegmentedTabHeader
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Dimension
import java.awt.GridBagLayout
import java.nio.file.Files
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.border.EmptyBorder

/**
 * "AI > Skill" settings page: segmented My / Skill Market shell; project-level skills are
 * retired — manage them by hand under <project>/.deveco/skills/ (the backend still
 * discovers them; #2096 migrates legacy on-disk skills on the first startup after the
 * upgrade).
 */
class SkillSettingsConfigurable(private val project: com.intellij.openapi.project.Project) : Configurable {
    private val log = Logger.getInstance(SkillSettingsConfigurable::class.java)
    private val mainPanel = JPanel(BorderLayout())

    private var mineSection: MineSkillSection? = null
    private var marketPanel: MarketTabPanel? = null

    private val tabHeader by lazy { SegmentedTabHeader(listOf(mineLabel(), marketLabel())) { selectTab(it) } }
    private val searchField: SearchTextField = SearchTextField(false).apply {
        textEditor.emptyText.text = MyMessageBundle.message("skill.market.search.placeholder")
        // V2.2 size is 186x34 (not 180x28): the Darcula border insets its outline 3px per
        // side, so a 34px box shows a 28px outline matched with the segmented tab.
        preferredSize = Dimension(SEARCH_FIELD_WIDTH, SEARCH_FIELD_HEIGHT)
        maximumSize = Dimension(SEARCH_FIELD_WIDTH, SEARCH_FIELD_HEIGHT)
        textEditor.preferredSize = Dimension(SEARCH_FIELD_WIDTH, SEARCH_FIELD_HEIGHT)
        textEditor.maximumSize = Dimension(SEARCH_FIELD_WIDTH, SEARCH_FIELD_HEIGHT)
        addDocumentListener(
            object : com.intellij.ui.DocumentAdapter() {
                override fun textChanged(e: javax.swing.event.DocumentEvent) = onMarketSearchChanged()
            },
        )
    }
    private val cards = CardLayout()
    private val cardPanel = JPanel(cards)
    private var marketCreated = false

    private var originalSkills: List<SkillEntry> = emptyList()
    private var currentSkills: MutableList<SkillEntry> = mutableListOf()

    override fun getDisplayName(): String = MyMessageBundle.message("settings.skill.displayName")

    override fun createComponent(): JComponent {
        mainPanel.removeAll()
        // The rows provider (not the list instance): reload() reassigns currentSkills,
        // so a captured list reference would go stale — the section must re-resolve.
        mineSection = MineSkillSection(project, { currentSkills }, ::refreshSections)
        cardPanel.add(mineSection!!.component, MINE_CARD)
        // The market card is built lazily on first tab selection (no network just for opening Settings).
        cardPanel.add(JPanel(), MARKET_CARD)

        val headerRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            // The 34px search box defines the row height. The tab top keeps only the
            // 3px GridBag centering gap (its visible outline aligns with the Models
            // page), while the 5px bottom border + 3px gap preserve the UCD 8px to
            // the content below (39px row, design px scaled by JBUI).
            border = com.intellij.util.ui.JBUI.Borders.empty(0, 0, 5, 0)
            // GridBag keeps the 28px segmented tab at its preferred size and centers it in the row.
            add(
                JPanel(GridBagLayout()).apply {
                    isOpaque = false
                    add(tabHeader)
                },
                BorderLayout.WEST,
            )
            add(searchPanel(), BorderLayout.EAST)
        }
        mainPanel.add(headerRow, BorderLayout.NORTH)
        mainPanel.add(cardPanel, BorderLayout.CENTER)
        searchField.isVisible = false
        reload()
        return mainPanel
    }

    private fun mineLabel(): String = MyMessageBundle.message("skill.tab.mine")
    private fun marketLabel(): String = MyMessageBundle.message("skill.tab.market")

    private fun searchPanel(): JComponent = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        // 20px right margin, matching the detail column so both right edges align.
        border = EmptyBorder(0, 0, 0, 20)
        add(Box.createHorizontalGlue())
        add(searchField)
        // Hold the 34px row height on the "Mine" tab too (the field is hidden there).
        add(Box.createVerticalStrut(SEARCH_FIELD_HEIGHT))
    }

    private fun selectTab(index: Int) {
        if (index == MARKET_TAB) {
            if (!marketCreated) {
                marketCreated = true
                marketPanel = MarketTabPanel(project, MarketUiListener { reload() })
                cardPanel.add(marketPanel, MARKET_CARD)
                // The search field outlives the market panel; re-apply any text left in it.
                if (searchField.text.isNotBlank()) marketPanel?.onSearchChanged(searchField.text)
            }
            marketPanel?.onTabShown()
            searchField.isVisible = true
        } else {
            searchField.isVisible = false
        }
        cards.show(cardPanel, if (index == MARKET_TAB) MARKET_CARD else MINE_CARD)
    }

    private fun onMarketSearchChanged() {
        marketPanel?.onSearchChanged(searchField.text)
    }

    override fun isModified(): Boolean {
        if (originalSkills.size != currentSkills.size) return true
        val origMap = originalSkills.associateBy { it.name }
        for (cur in currentSkills) {
            val orig = origMap[cur.name]
            if (orig == null) return true
            if (orig.enabled != cur.enabled) return true
        }
        return false
    }

    // Single-flight guard: the dialog can re-invoke apply() while a slow save is
    // still running (OK always applies; Apply stays enabled while isModified()
    // reports changes). A second invocation is queued instead of starting a second
    // task — two concurrent saves would work off the same stale baseline and
    // double-import/double-PATCH.
    private var applyInFlight = false
    private var reapplyRequested = false

    // Bumped by reset() and by each apply() that starts a task. A completion tail
    // from an invalidated run drops its dialogs, baseline write and reload so it
    // cannot clobber the newer table/baseline; the abandoned run's store writes
    // still land, and a re-apply queued after the reset is still run by that tail.
    private var applyGeneration = 0

    override fun apply() {
        if (applyInFlight) {
            reapplyRequested = true
            return
        }
        applyInFlight = true
        val generation = ++applyGeneration
        // The completion tail must run while this (by default modal) settings dialog
        // is still open: a plain invokeLater from the pooled thread defaults to
        // ModalityState.nonModal(), which is only dispatched once every modal dialog
        // closes — the flag release, baseline write, error dialogs and reload would
        // all queue until the user dismisses the dialog. Capturing the current state
        // on the EDT keeps the completion inside the dialog, and the posted state is
        // still accepted after the dialog closes (OK flow), so nothing is lost there.
        val modality = com.intellij.openapi.application.ModalityState.current()
        // EDT snapshots: the EDT keeps reading originalSkills/currentSkills
        // (isModified, reset, reload tails) while the save runs, so the pooled
        // task works on copies taken before it starts. apply() itself runs on the
        // EDT inside the settings dialog's OK flow — blocking here on the pooled
        // save (skill file IO plus backend HTTP refresh) froze the dialog and the
        // whole IDE for the round trip (#1925), so the completion dialogs and the
        // reload run from the pooled task's EDT tail instead.
        val baseline = originalSkills.toList()
        val currentSnapshot = currentSkills.toList()
        ApplicationManager.getApplication().executeOnPooledThread {
            val errors = mutableListOf<Pair<String, String>>()
            val applied = applySkillChanges(baseline, currentSnapshot, errors)
            ApplicationManager.getApplication().invokeLater({
                // The background part has ended, so future applies may start even
                // when this tail is discarded.
                applyInFlight = false
                if (generation != applyGeneration) {
                    // A reset superseded this save: its dialogs, baseline write and
                    // reload must not land. A re-apply queued after the reset is live
                    // user intent (reset() absorbed pre-reset queue entries by
                    // clearing the flag), so it runs here with fresh snapshots;
                    // otherwise refresh once so the table reflects this run's
                    // background writes instead of staying stale until reopen.
                    if (reapplyRequested) {
                        reapplyRequested = false
                        apply()
                        return@invokeLater
                    }
                    reload()
                    marketPanel?.refreshStatusesOnly()
                    return@invokeLater
                }
                // Partial baseline: an enabled toggle counts as applied only once
                // its PATCH ran — a save that died mid-PATCH leaves the baseline on
                // the old value so isModified() keeps the toggle retryable.
                originalSkills = applied
                for (error in errors) {
                    Messages.showMessageDialog(error.second, error.first, Messages.getErrorIcon())
                }
                if (reapplyRequested) {
                    reapplyRequested = false
                    // The queued run applies with the current table state, so edits
                    // made while the save ran are included; skip the reload so those
                    // pending edits are not clobbered from the store.
                    apply()
                    return@invokeLater
                }
                // Edits made while the save ran are live user intent, and so are
                // toggles whose PATCH never ran — the reload refreshes store state
                // and installed paths but keeps both, instead of reverting them.
                reload(preservePendingEdits = true)
                marketPanel?.refreshStatusesOnly()
            }, modality)
        }
    }

    /**
     * Pooled side of [apply]: deletes/imports, backend refresh, enabled PATCHes; fills
     * [errors] and returns the partial baseline for the EDT tail to commit. Works off
     * the EDT-taken [baseline] snapshot — originalSkills keeps being read (and reset()
     * keeps rewriting it) on the EDT while the save runs. Never throws, so the caller's
     * completion tail is always scheduled even when the save dies halfway.
     */
    private fun applySkillChanges(
        baseline: List<SkillEntry>,
        currentSnapshot: List<SkillEntry>,
        errors: MutableList<Pair<String, String>>,
    ): List<SkillEntry> {
        val currentKeys = currentSnapshot.map { it.name }.toSet()
        val originalKeys = baseline.map { it.name }.toSet()
        val appliedKeys = (originalKeys intersect currentKeys).toMutableSet()
        // Enabled toggles whose PATCH actually ran. The partial baseline must not mark
        // a toggle as applied when the save died before its setEnabled call —
        // isModified() would hide the pending change and the user could never retry it.
        val appliedEnabledKeys = mutableSetOf<String>()
        try {
            var structuralChange = applyDeletes(baseline, currentKeys, appliedKeys, errors)
            structuralChange = applyImports(currentSnapshot, originalKeys, appliedKeys, errors) || structuralChange
            if (structuralChange) refreshBackendAfterStructuralChange()
            applyEnabledChanges(baseline, currentSnapshot, appliedKeys, appliedEnabledKeys)
            for (p in com.intellij.openapi.project.ProjectManager.getInstance().openProjects) {
                SkillStore.notifyChanged(
                    p,
                )
            }
        } catch (t: Throwable) {
            // Expected failures come back as ImportResult errors; anything here is a bug
            // or an unguarded IO path — log it and let the partial baseline below record
            // what did land so the rest stays retryable.
            log.error("Skill settings apply failed", t)
        }
        return currentSnapshot.filter { it.name in appliedKeys }.map { entry ->
            val orig = baseline.find { it.name == entry.name }
            if (orig != null && orig.enabled != entry.enabled && entry.name !in appliedEnabledKeys) orig else entry
        }
    }

    /**
     * Deletes rows the user removed; returns true when at least one was deleted.
     * Each delete holds the market op slot: a concurrent market update would
     * re-create the directory mid-delete and resurrect the skill.
     */
    private fun applyDeletes(
        baseline: List<SkillEntry>,
        currentKeys: Set<String>,
        appliedKeys: MutableSet<String>,
        errors: MutableList<Pair<String, String>>,
    ): Boolean {
        var deleted = false
        for (entry in baseline) {
            if (entry.name !in currentKeys) {
                if (!SkillMarketManager.tryBeginOp(entry.name)) {
                    log.warn("Skipped deleting '${entry.name}': a marketplace operation is in flight")
                    errors.add(
                        MyMessageBundle.message("skill.market.state.error.title") to
                            MyMessageBundle.message("skill.market.delete.skipped", entry.name),
                    )
                    continue
                }
                try {
                    SkillStore.delete(entry, project, refresh = false)
                    SkillMarketManager.onLocalSkillDeleted(entry.name)
                    appliedKeys.remove(entry.name)
                    deleted = true
                } finally {
                    SkillMarketManager.endOp(entry.name)
                }
            }
        }
        return deleted
    }

    /** Imports pending rows; returns true when at least one import succeeded. */
    private fun applyImports(
        currentSnapshot: List<SkillEntry>,
        originalKeys: Set<String>,
        appliedKeys: MutableSet<String>,
        errors: MutableList<Pair<String, String>>,
    ): Boolean {
        var imported = false
        for (entry in currentSnapshot) {
            if (entry.name in originalKeys) continue
            val result = SkillStore.importSkill(entry.skillMdPath, entry.type, project, refresh = false)
            if (result.outcome == ImportOutcome.SUCCESS) {
                appliedKeys.add(entry.name)
                imported = true
            } else {
                errors.add(MyMessageBundle.message("skill.import.title", entry.name) to result.message)
            }
        }
        return imported
    }

    /** GLOBAL changes affect every open project; wait for re-discovery before the enabled PATCHes. */
    private fun refreshBackendAfterStructuralChange() {
        val service = project.getService(org.deveco.code.acp.AcpClientService::class.java)
        var currentRefreshed = false
        for (p in com.intellij.openapi.project.ProjectManager.getInstance().openProjects) {
            val refreshed = runCatching {
                p.getService(org.deveco.code.acp.AcpClientService::class.java)?.refreshInstanceConfig()
            }
                .onFailure { log.warn("Instance refresh failed after apply in ${p.name}", it) }
                .isSuccess
            if (refreshed && p === project) currentRefreshed = true
        }
        if (currentRefreshed) {
            // Belt-and-braces barrier: PATCH /skill/:name 404s against a not-yet-rediscovered skill.
            runCatching { SkillStore.stableSkillEntries(service) }
                .onFailure { log.warn("Skill re-discovery poll failed after refresh", it) }
        }
    }

    /** PATCHes rows whose enabled state actually changed; records the ones that ran. */
    private fun applyEnabledChanges(
        baseline: List<SkillEntry>,
        currentSnapshot: List<SkillEntry>,
        appliedKeys: Set<String>,
        appliedEnabledKeys: MutableSet<String>,
    ) {
        for (entry in currentSnapshot) {
            if (entry.name !in appliedKeys) continue
            val orig = baseline.find { it.name == entry.name }
            val origEnabled = orig?.enabled ?: true
            if (origEnabled != entry.enabled) {
                SkillStore.setEnabled(entry.name, entry.type, entry.enabled, project)
                appliedEnabledKeys.add(entry.name)
            }
        }
    }

    override fun reset() {
        // Invalidate an in-flight save's completion tail: the reload below rebuilds
        // the table and baseline, and the old tail would overwrite both with the
        // pre-reset result. The save's store writes still complete in the background.
        applyGeneration++
        reapplyRequested = false
        reload()
    }

    override fun disposeUIResources() {
        marketPanel?.dispose()
        marketPanel = null
        marketCreated = false
        mineSection = null
    }

    // preservePendingEdits (apply completion): edits made while the save ran are
    // live user intent — toggles keep the table value and rows removed after the
    // save's snapshot stay removed — so the store refresh cannot silently revert
    // them. reset()/createComponent pass the default and discard pending edits.
    private fun reload(preservePendingEdits: Boolean = false) {
        // listAll hits the DevEco Code HTTP endpoint, so run it off-EDT and refresh on EDT.
        ApplicationManager.getApplication().executeOnPooledThread {
            val loaded = runCatching { SkillStore.listAll(project) }.getOrElse { emptyList() }
            ApplicationManager.getApplication().invokeLater({
                // Preserve pending import rows; the existence check keeps deleted skills from resurrecting.
                val loadedKeys = loaded.map { it.name }.toSet()
                val pending = currentSkills.filter { it.name !in loadedKeys && Files.exists(it.skillMdPath) }
                val merged = if (!preservePendingEdits) {
                    loaded + pending
                } else {
                    val tableBefore = currentSkills.associateBy { it.name }
                    val baselineBefore = originalSkills.associateBy { it.name }
                    // Drop only rows the user removed after the save's snapshot (in the
                    // baseline, gone from the table) so a pending delete is not
                    // resurrected; keep toggles that diverge from the baseline the
                    // completion tail just wrote — they are either edits made during
                    // the save or toggles whose PATCH never ran, and both must stay
                    // visible and retryable.
                    loaded
                        .filter { row -> tableBefore[row.name] != null || baselineBefore[row.name] == null }
                        .map { row ->
                            val cur = tableBefore[row.name]
                            if (cur != null && cur.enabled != row.enabled) row.copy(enabled = cur.enabled) else row
                        } + pending
                }
                originalSkills = loaded
                currentSkills = merged.toMutableList()
                mineSection?.refresh(currentSkills)
            }, com.intellij.openapi.application.ModalityState.any())
        }
    }

    private fun refreshSections() {
        mineSection?.refresh(currentSkills)
    }

    companion object {
        private const val MINE_CARD = "mine"
        private const val MARKET_CARD = "market"
        private const val MARKET_TAB = 1

        // V2.2: the Darcula border insets its outline 3px per side, so the visible outline is 180x28.
        private const val SEARCH_FIELD_WIDTH = 186
        private const val SEARCH_FIELD_HEIGHT = 34
    }
}
