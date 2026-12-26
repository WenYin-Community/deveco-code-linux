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
            // V2.2: the 34px search box defines the row height; 5px margin + 3px gap keep the
            // tab's visual 8px margins and the 44px row of the previous 28px layout.
            border = EmptyBorder(5, 0, 5, 0)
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

    override fun apply() {
        val errors = mutableListOf<Pair<String, String>>()
        val currentSnapshot = currentSkills.toList()
        // The EDT waits on `.get()` (pre-existing behavior); the pooled block fills `errors`.
        ApplicationManager.getApplication().executeOnPooledThread {
            applySkillChanges(currentSnapshot, errors)
        }.get()

        for (error in errors) {
            Messages.showMessageDialog(error.second, error.first, Messages.getErrorIcon())
        }
        reload()
        marketPanel?.refreshStatusesOnly()
    }

    /** Pooled side of [apply]: deletes/imports, backend refresh, enabled PATCHes; fills [errors]. */
    private fun applySkillChanges(currentSnapshot: List<SkillEntry>, errors: MutableList<Pair<String, String>>) {
        val currentKeys = currentSnapshot.map { it.name }.toSet()
        val originalKeys = originalSkills.map { it.name }.toSet()
        val appliedKeys = (originalKeys intersect currentKeys).toMutableSet()
        var structuralChange = applyDeletes(currentKeys, appliedKeys, errors)
        structuralChange = applyImports(currentSnapshot, originalKeys, appliedKeys, errors) || structuralChange
        if (structuralChange) refreshBackendAfterStructuralChange()
        applyEnabledChanges(currentSnapshot, appliedKeys)
        for (p in com.intellij.openapi.project.ProjectManager.getInstance().openProjects) SkillStore.notifyChanged(p)
        originalSkills = currentSnapshot.filter { it.name in appliedKeys }
    }

    /**
     * Deletes rows the user removed; returns true when at least one was deleted.
     * Each delete holds the market op slot: a concurrent market update would
     * re-create the directory mid-delete and resurrect the skill.
     */
    private fun applyDeletes(
        currentKeys: Set<String>,
        appliedKeys: MutableSet<String>,
        errors: MutableList<Pair<String, String>>,
    ): Boolean {
        var deleted = false
        for (entry in originalSkills) {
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

    /** PATCHes rows whose enabled state actually changed. */
    private fun applyEnabledChanges(currentSnapshot: List<SkillEntry>, appliedKeys: Set<String>) {
        for (entry in currentSnapshot) {
            if (entry.name !in appliedKeys) continue
            val orig = originalSkills.find { it.name == entry.name }
            val origEnabled = orig?.enabled ?: true
            if (origEnabled != entry.enabled) {
                SkillStore.setEnabled(entry.name, entry.type, entry.enabled, project)
            }
        }
    }

    override fun reset() {
        reload()
    }

    override fun disposeUIResources() {
        marketPanel?.dispose()
        marketPanel = null
        marketCreated = false
        mineSection = null
    }

    private fun reload() {
        // listAll hits the DevEco Code HTTP endpoint, so run it off-EDT and refresh on EDT.
        ApplicationManager.getApplication().executeOnPooledThread {
            val loaded = runCatching { SkillStore.listAll(project) }.getOrElse { emptyList() }
            ApplicationManager.getApplication().invokeLater({
                // Preserve pending import rows; the existence check keeps deleted skills from resurrecting.
                val loadedKeys = loaded.map { it.name }.toSet()
                val pending = currentSkills.filter { it.name !in loadedKeys && Files.exists(it.skillMdPath) }
                val merged = loaded + pending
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
