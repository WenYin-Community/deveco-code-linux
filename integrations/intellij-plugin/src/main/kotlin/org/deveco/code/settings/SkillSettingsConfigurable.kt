package org.deveco.code.settings

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import org.deveco.code.MyMessageBundle
import org.deveco.code.settings.skillmarket.MarketTabPanel
import org.deveco.code.settings.skillmarket.MarketUiListener
import org.deveco.code.skill.ImportOutcome
import org.deveco.code.skill.SkillEntry
import org.deveco.code.skill.SkillStore
import org.deveco.code.skill.SkillType
import org.deveco.code.skill.market.SkillMarketManager
import org.deveco.code.ui.SegmentedTabHeader
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer

/**
 * "AI > Skill" settings page: segmented My / Skill Market shell; project-level skills are
 * retired (legacy on-disk skills migrate on first startup after the upgrade).
 */
class SkillSettingsConfigurable(private val project: com.intellij.openapi.project.Project) : Configurable {
    private val log = Logger.getInstance(SkillSettingsConfigurable::class.java)
    private val mainPanel = JPanel(BorderLayout())

    private var mineSection: SkillSectionPanel? = null
    private var marketPanel: MarketTabPanel? = null

    private val tabHeader by lazy { SegmentedTabHeader(listOf(mineLabel(), marketLabel())) { selectTab(it) } }
    private val searchField: SearchTextField = SearchTextField(false).apply {
        textEditor.emptyText.text = MyMessageBundle.message("skill.market.search.placeholder")
        textEditor.preferredSize = Dimension(SEARCH_FIELD_WIDTH, SEARCH_FIELD_HEIGHT)
        textEditor.maximumSize = Dimension(SEARCH_FIELD_WIDTH, SEARCH_FIELD_HEIGHT)
        addDocumentListener(
            object : com.intellij.ui.DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) = onMarketSearchChanged()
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
        mineSection = SkillSectionPanel(SkillType.GLOBAL)
        cardPanel.add(mineSection!!.component, MINE_CARD)
        // The market card is built lazily on first tab selection (no network
        // traffic just because the Settings dialog opened).
        cardPanel.add(JPanel(), MARKET_CARD)

        val headerRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            // 8px above and below the tab row (design: the tab strip and the
            // content below are left-aligned and 8px apart vertically).
            border = EmptyBorder(8, 0, 8, 0)
            add(tabHeader, BorderLayout.WEST)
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
        border = EmptyBorder(0, 0, 0, 0)
        add(Box.createHorizontalGlue())
        add(searchField)
    }

    private fun selectTab(index: Int) {
        if (index == MARKET_TAB) {
            if (!marketCreated) {
                marketCreated = true
                marketPanel = MarketTabPanel(project, MarketUiListener { reload() })
                cardPanel.add(marketPanel, MARKET_CARD)
                // The search field outlives the market panel (page re-creation
                // after disposeUIResources); re-apply any text left in it.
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
        // The EDT waits on `.get()` (pre-existing behavior); the pooled block
        // fills `errors`, whose visibility is guaranteed by that join.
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
        var structuralChange = applyDeletes(currentKeys, appliedKeys)
        structuralChange = applyImports(currentSnapshot, originalKeys, appliedKeys, errors) || structuralChange
        if (structuralChange) refreshBackendAfterStructuralChange()
        applyEnabledChanges(currentSnapshot, appliedKeys)
        for (p in com.intellij.openapi.project.ProjectManager.getInstance().openProjects) SkillStore.notifyChanged(p)
        originalSkills = currentSnapshot.filter { it.name in appliedKeys }
    }

    /** Deletes rows the user removed; returns true when at least one was deleted. */
    private fun applyDeletes(currentKeys: Set<String>, appliedKeys: MutableSet<String>): Boolean {
        var deleted = false
        for (entry in originalSkills) {
            if (entry.name !in currentKeys) {
                SkillStore.delete(entry, project, refresh = false)
                SkillMarketManager.onLocalSkillDeleted(entry.name)
                appliedKeys.remove(entry.name)
                deleted = true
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
        // listAll hits the DevEco Code HTTP endpoint, so run it off-EDT and
        // refresh the table on EDT to avoid freezing the Settings dialog.
        ApplicationManager.getApplication().executeOnPooledThread {
            val loaded = runCatching { SkillStore.listAll(project) }.getOrElse { emptyList() }
            // ModalityState.any(): plain invokeLater from a pooled thread would
            // queue non-modally and only run after the dialog closes.
            ApplicationManager.getApplication().invokeLater({
                // Preserve pending import rows so the user can retry without re-picking;
                // the existence check keeps deleted skills from resurrecting.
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

    private inner class SkillSectionPanel(val type: SkillType) {
        private val model = SkillTableModel(type)
        private val table: JTable
        private lateinit var toolbar: ActionToolbar
        val component: JComponent

        init {
            table = JBTable(model).apply {
                rowHeight = SKILL_TABLE_ROW_HEIGHT
                autoCreateRowSorter = true
                setShowGrid(false)
                intercellSpacing = Dimension(0, 0)
                // Stretch over the whole viewport so the area below the last row
                // is painted with the table background instead of showing the
                // scroll pane/panel background through (visible in light themes).
                fillsViewportHeight = true
                // Empty state is painted inside the table. Swapping the viewport
                // view (label <-> table) changed this section's preferred height
                // on data load, and BoxLayout split it across both sections.
                emptyText.setText(MyMessageBundle.message("skill.empty"))
                // Keep hover behavior identical to the previous plain JTable.
                setExpandableItemsEnabled(false)
                columnModel.getColumn(0).cellRenderer = CheckboxRenderer()
                columnModel.getColumn(0).preferredWidth = SKILL_ICON_COLUMN_PREF_WIDTH
                columnModel.getColumn(0).minWidth = SKILL_ICON_COLUMN_MIN_WIDTH
                columnModel.getColumn(0).maxWidth = SKILL_ICON_COLUMN_MAX_WIDTH
                columnModel.getColumn(1).cellRenderer = SkillInfoRenderer()
                columnModel.getColumn(1).preferredWidth = SKILL_NAME_COLUMN_WIDTH
                setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
                tableHeader.isVisible = false
                preferredScrollableViewportSize =
                    Dimension(SKILL_TABLE_VIEWPORT_WIDTH, SKILL_TABLE_VISIBLE_ROWS * SKILL_TABLE_ROW_HEIGHT)
            }

            val importAction = makeAction(AllIcons.General.Add, "skill.tooltip.import", { true }) { importSkill() }
            val deleteAction =
                makeAction(AllIcons.General.Remove, "skill.tooltip.delete", {
                    table.selectedRowCount > 0 && selectedEntries().none { it.bundled }
                }) { deleteSelected() }

            val actionGroup = DefaultActionGroup().apply {
                add(importAction)
                add(deleteAction)
            }
            toolbar = ActionManager.getInstance().createActionToolbar(
                "skillToolbar_${type.name}",
                actionGroup,
                true,
            )

            table.selectionModel.addListSelectionListener {
                ApplicationManager.getApplication().invokeLater { toolbar.updateActionsImmediately() }
            }

            attachHoverTracking(table)

            component = buildPanel()
        }

        fun refresh(all: List<SkillEntry>) {
            model.items = all.filter { it.type == type }
            ApplicationManager.getApplication().invokeLater { toolbar.updateActionsImmediately() }
        }

        private fun buildPanel(): JComponent {
            val panel = JPanel(BorderLayout())
            val north = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
            val titleLabel = JBLabel(MyMessageBundle.message(type.sectionKey)).apply {
                font = font.deriveFont(Font.BOLD, 14f)
                border = EmptyBorder(0, 0, 2, 0)
                alignmentX = JPanel.LEFT_ALIGNMENT
            }
            val descLabel = JBLabel(MyMessageBundle.message(type.descriptionKey)).apply {
                foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
                alignmentX = JPanel.LEFT_ALIGNMENT
            }
            val titleRow = JPanel(GridBagLayout()).apply {
                isOpaque = false
                alignmentX = JPanel.LEFT_ALIGNMENT
                val gbc = GridBagConstraints().apply {
                    anchor = GridBagConstraints.CENTER
                    fill = GridBagConstraints.NONE
                    gridy = 0
                    weightx = 0.0
                    insets = java.awt.Insets(0, 0, 0, 8)
                }
                gbc.gridx = 0
                add(titleLabel, gbc)
                gbc.fill = GridBagConstraints.HORIZONTAL
                gbc.weightx = 1.0
                gbc.insets = java.awt.Insets(0, 0, 0, 0)
                gbc.gridx = 1
                add(javax.swing.JSeparator(), gbc)
            }
            north.add(titleRow)
            north.add(descLabel)
            north.add(Box.createVerticalStrut(4))
            panel.add(north, BorderLayout.NORTH)

            toolbar.targetComponent = panel
            val tablePanel = JPanel(BorderLayout()).apply {
                border = javax.swing.BorderFactory.createMatteBorder(1, 1, 1, 1, JBColor.border())
            }
            val toolbarPanel = JPanel(BorderLayout()).apply {
                isOpaque = true
                background = JBColor.namedColor("TableHeader.background", 0xF2F2F2)
                border = javax.swing.BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border())
                // An opaque ActionToolbar paints its own Panel.background, which
                // shows as a differently-colored block beside the buttons.
                toolbar.component.isOpaque = false
                add(toolbar.component, BorderLayout.WEST)
            }
            val scrollPane = JScrollPane(table).apply {
                border = EmptyBorder(0, 0, 0, 0)
            }
            tablePanel.add(toolbarPanel, BorderLayout.NORTH)
            tablePanel.add(scrollPane, BorderLayout.CENTER)
            panel.add(tablePanel, BorderLayout.CENTER)

            return panel
        }

        private fun selectedEntries(): List<SkillEntry> = table.selectedRows.toList().mapNotNull { row ->
            model.items.getOrNull(table.convertRowIndexToModel(row))
        }

        private fun importSkill() {
            val typeName = MyMessageBundle.message(type.sectionKey)
            // chooseJars/chooseJarsAsFiles must be set for .zip sources to be
            // visible and returned as a plain file on IDE 243, whose descriptor
            // hides archives unless one of them is set. On 261 both flags fold
            // into chooseFiles, so behavior there is unchanged.
            val descriptor = FileChooserDescriptor(true, true, true, true, false, false).apply {
                title = MyMessageBundle.message("skill.import.title", typeName)
                description = "Choose a Skill folder or .zip archive containing exactly one SKILL.md"
            }
            val initialFile = lastImportDir()
                ?: project.basePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }
                ?: LocalFileSystem.getInstance().findFileByPath(System.getProperty("user.home"))
            val virtualFile = FileChooser.chooseFile(descriptor, project, initialFile) ?: return
            rememberImportDir(virtualFile)

            val name = virtualFile.name
            val isDir = virtualFile.isDirectory
            val isZip = name.endsWith(".zip", ignoreCase = true)
            if (!isDir && !isZip) {
                Messages.showMessageDialog(
                    "Please choose a Skill folder or .zip archive containing exactly one SKILL.md",
                    MyMessageBundle.message("skill.import.title", typeName),
                    Messages.getWarningIcon(),
                )
                return
            }

            val sourcePath = Path.of(virtualFile.path)
            // Validate synchronously at selection time so the row is added (and
            // Apply becomes enabled) the moment the chooser closes; a bad source
            // shows an error dialog now and never enters the list. The actual
            // install is deferred to Apply.
            val preview = try {
                org.deveco.code.skill.SkillInstaller.preview(sourcePath)
            } catch (e: org.deveco.code.skill.SkillInstaller.SkillImportException) {
                Messages.showMessageDialog(
                    e.message,
                    MyMessageBundle.message("skill.import.title", typeName),
                    Messages.getErrorIcon(),
                )
                return
            } catch (e: Exception) {
                Messages.showMessageDialog(
                    e.message ?: e.javaClass.simpleName,
                    MyMessageBundle.message("skill.import.title", typeName),
                    Messages.getErrorIcon(),
                )
                return
            }
            // Within-scope duplicate check at selection time: reject if a skill
            // with this name already exists — either a row already in the
            // table, or one already on disk (checked synchronously so we don't
            // miss it when the async reload hasn't finished).
            if (currentSkills.any { it.name == preview.name } ||
                SkillStore.targetExists(preview.name, type, project)
            ) {
                Messages.showMessageDialog(
                    MyMessageBundle.message("skill.import.duplicate"),
                    MyMessageBundle.message("skill.import.title", typeName),
                    Messages.getWarningIcon(),
                )
                return
            }
            currentSkills.add(SkillEntry(preview.name, sourcePath, type, true, preview.description))
            refreshSections()
        }

        // The original code always started at project.basePath, ignoring where
        // the user browsed to last time. The platform's built-in last-opened-
        // file store is shared across every IDE file chooser and ignored by
        // 261's native dialog, so we keep a dedicated per-import memory.
        private fun lastImportDir(): VirtualFile? {
            val path = PropertiesComponent.getInstance(project).getValue(LAST_IMPORT_DIR_KEY) ?: return null
            return LocalFileSystem.getInstance().findFileByPath(path)
        }

        // Record at selection time, not on successful import: after a rejected
        // pick the user most likely continues browsing the same directory.
        private fun rememberImportDir(file: VirtualFile) {
            val dir = if (file.isDirectory) file else file.parent
            if (dir != null && dir.isValid) {
                PropertiesComponent.getInstance(project).setValue(LAST_IMPORT_DIR_KEY, dir.path)
            }
        }

        private fun deleteSelected() {
            val entries = selectedEntries()
            if (entries.isEmpty() || entries.any { it.bundled }) return
            val names = entries.joinToString(", ") { it.name }
            val confirmed = Messages.showYesNoDialog(
                MyMessageBundle.message("skill.delete.confirm", names),
                MyMessageBundle.message("skill.delete.title"),
                Messages.getQuestionIcon(),
            )
            if (confirmed == Messages.YES) {
                currentSkills.removeAll(entries)
                refreshSections()
            }
        }
    }

    private inner class SkillTableModel(val type: SkillType) : AbstractTableModel() {
        private var itemsBacking: List<SkillEntry> = emptyList()

        var items: List<SkillEntry>
            get() = itemsBacking
            set(value) {
                itemsBacking = value
                fireTableDataChanged()
            }

        override fun getRowCount(): Int = items.size
        override fun getColumnCount(): Int = 2
        override fun getColumnName(column: Int): String = ""

        override fun getValueAt(row: Int, col: Int): Any = when (col) {
            0 -> items[row].enabled
            1 -> items[row]
            else -> ""
        }

        override fun getColumnClass(col: Int): Class<*> = when (col) {
            0 -> java.lang.Boolean::class.java
            else -> Any::class.java
        }

        override fun isCellEditable(row: Int, col: Int): Boolean = col == 0

        override fun setValueAt(value: Any?, row: Int, col: Int) {
            if (col == 0 && value is Boolean) {
                val entry = items[row]
                val idx = currentSkills.indexOfFirst { it.name == entry.name }
                if (idx >= 0) {
                    currentSkills[idx] = currentSkills[idx].copy(enabled = value)
                }
                // Bypass the items setter: it fires fireTableDataChanged, a full
                // reset that repaints the table and clears the selection per toggle.
                itemsBacking = itemsBacking.mapIndexed { i, e -> if (i == row) e.copy(enabled = value) else e }
                fireTableRowsUpdated(row, row)
            }
        }
    }

    // A plain centered JCheckBox renders pixel-identically to the default
    // Boolean editor, so toggling never moves the checkbox.
    private class CheckboxRenderer :
        javax.swing.JCheckBox(),
        TableCellRenderer {
        init {
            isOpaque = true
            horizontalAlignment = javax.swing.SwingConstants.CENTER
        }

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component {
            // The isSelected parameter shadows the property; qualify explicitly.
            this.isSelected = value as? Boolean ?: false
            background = rowBackground(table, row, isSelected)
            return this
        }
    }

    private class SkillInfoRenderer :
        JPanel(GridBagLayout()),
        TableCellRenderer {
        private val nameLabel = JBLabel()
        private val descLabel = JBLabel()

        init {
            isOpaque = true
            border = EmptyBorder(2, 6, 2, 8)
            val gbc = GridBagConstraints().apply {
                anchor = GridBagConstraints.WEST
                fill = GridBagConstraints.NONE
                gridy = 0
                weightx = 0.0
            }
            gbc.gridx = 0
            add(nameLabel, gbc)
            gbc.gridx = 1
            add(Box.createHorizontalStrut(8), gbc)
            gbc.weightx = 1.0
            gbc.gridx = 2
            add(descLabel, gbc)
        }

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component {
            val entry = value as? SkillEntry ?: return this
            nameLabel.text = entry.name
            // Tooltip shows the on-disk SKILL.md location (the DevEco-Code-reported
            // installed path after reload), so users can see where it was stored.
            nameLabel.toolTipText = entry.skillMdPath.toString().ifBlank { entry.name }
            nameLabel.font = nameLabel.font.deriveFont(Font.BOLD)
            val desc = entry.description
            descLabel.text = if (desc.length > MAX_DESC_PREVIEW_LEN) desc.take(MAX_DESC_PREVIEW_LEN) + "..." else desc
            descLabel.toolTipText = desc
            if (isSelected) {
                background = table.selectionBackground
                nameLabel.foreground = table.selectionForeground
                descLabel.foreground = table.selectionForeground
            } else {
                background = rowBackground(table, row, isSelected)
                val enabled = entry.enabled
                nameLabel.foreground = if (enabled) {
                    JBColor.foreground()
                } else {
                    JBColor.namedColor("Label.disabledForeground", 0x999999)
                }
                descLabel.foreground = if (enabled) {
                    JBColor.namedColor("Label.infoForeground", 0x6C707E)
                } else {
                    JBColor.namedColor("Label.disabledForeground", 0x999999)
                }
            }
            return this
        }
    }

    private fun attachHoverTracking(table: JTable) {
        table.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val row = table.rowAtPoint(e.point)
                val prev = table.getClientProperty("hoveredRow") as? Int ?: -1
                if (row != prev) {
                    table.putClientProperty("hoveredRow", row)
                    table.repaint()
                }
            }
        })
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) {
                table.putClientProperty("hoveredRow", -1)
                table.repaint()
            }
        })
    }

    companion object {
        private const val LAST_IMPORT_DIR_KEY = "deveco.code.skill.import.lastDir"
        private const val MINE_CARD = "mine"
        private const val MARKET_CARD = "market"
        private const val MARKET_TAB = 1
        private const val SEARCH_FIELD_WIDTH = 180
        private const val SEARCH_FIELD_HEIGHT = 28

        private const val SKILL_TABLE_ROW_HEIGHT = 28
        private const val SKILL_TABLE_VISIBLE_ROWS = 5
        private const val MAX_DESC_PREVIEW_LEN = 60
        private const val SKILL_ICON_COLUMN_PREF_WIDTH = 24
        private const val SKILL_ICON_COLUMN_MIN_WIDTH = 22
        private const val SKILL_ICON_COLUMN_MAX_WIDTH = 26
        private const val SKILL_NAME_COLUMN_WIDTH = 400
        private const val SKILL_TABLE_VIEWPORT_WIDTH = 600

        private fun rowBackground(table: JTable, row: Int, isSelected: Boolean): java.awt.Color {
            val hoveredRow = table.getClientProperty("hoveredRow") as? Int ?: -1
            return when {
                isSelected -> table.selectionBackground

                // Dark-aware fallback: classic dark themes define no
                // Table.hoverBackground key, so a light-only default would leak
                // a light blue hover into dark UI. Values mirror JBUI's
                // DefaultRendererHoverBackground pair.
                row == hoveredRow -> JBColor.namedColor("Table.hoverBackground", JBColor(0xEDF5FC, 0x464A4D))

                else -> table.background
            }
        }

        private fun makeAction(
            icon: Icon?,
            tooltipKey: String,
            enabledCheck: () -> Boolean,
            action: () -> Unit,
        ): AnAction = object : AnAction() {
            init {
                if (icon != null) templatePresentation.icon = icon
                templatePresentation.text = MyMessageBundle.message(tooltipKey)
                templatePresentation.description = MyMessageBundle.message(tooltipKey)
            }
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) = action()
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = enabledCheck()
            }
        }
    }
}
