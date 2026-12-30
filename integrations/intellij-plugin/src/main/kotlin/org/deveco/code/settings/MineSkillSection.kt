package org.deveco.code.settings

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import org.deveco.code.MyMessageBundle
import org.deveco.code.skill.SkillEntry
import org.deveco.code.skill.SkillStore
import org.deveco.code.skill.SkillType
import java.awt.AlphaComposite
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.nio.file.Path
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultCellEditor
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.event.ListSelectionEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer

/**
 * The "Mine" tab of the Skill settings page: import/delete toolbar and the
 * skill table with enable toggles; rows live in the shared list returned by
 * [rows] (the owner reassigns its backing field — always resolve through the
 * provider, never cache the list instance).
 */
internal class MineSkillSection(
    private val project: Project,
    private val rows: () -> MutableList<SkillEntry>,
    private val onRowsChanged: () -> Unit,
    private val type: SkillType = SkillType.GLOBAL,
) {
    private val model = SkillTableModel()
    private val table: JTable
    private val deleteButton: JButton = iconButton(
        AllIcons.General.Remove,
        MyMessageBundle.message("skill.tooltip.delete"),
    ) { deleteSelected() }
    val component: JComponent

    init {
        // Disabled until the first refresh: deletion needs a loaded selection.
        deleteButton.isEnabled = false
        table = JBTable(model).apply {
            rowHeight = JBUI.scale(SKILL_TABLE_ROW_HEIGHT)
            autoCreateRowSorter = true
            setShowGrid(false)
            intercellSpacing = Dimension(0, 0)
            // Stretch over the viewport so the area below the last row paints with the table background.
            fillsViewportHeight = true
            // Empty state is painted inside the table (swapping the viewport view changed the height).
            emptyText.setText(MyMessageBundle.message("skill.empty"))
            setExpandableItemsEnabled(false)
            val toggle = CheckboxRenderer()
            columnModel.getColumn(0).cellRenderer = toggle
            // The toggle column is exactly the checkbox plus its 8px/6px side insets.
            val toggleColumnWidth = toggle.preferredSize.width
            columnModel.getColumn(0).apply {
                preferredWidth = toggleColumnWidth
                minWidth = toggleColumnWidth
                maxWidth = toggleColumnWidth
            }
            // The editor twin keeps the click-time checkbox from jumping sideways.
            columnModel.getColumn(0).cellEditor = DefaultCellEditor(toggleEditorComponent())
            columnModel.getColumn(1).cellRenderer = SkillInfoRenderer()
            columnModel.getColumn(1).preferredWidth = SKILL_NAME_COLUMN_WIDTH
            setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
            tableHeader.isVisible = false
            preferredScrollableViewportSize =
                Dimension(SKILL_TABLE_VIEWPORT_WIDTH, SKILL_TABLE_VISIBLE_ROWS * JBUI.scale(SKILL_TABLE_ROW_HEIGHT))
        }

        table.selectionModel.addListSelectionListener {
            ApplicationManager.getApplication().invokeLater { updateDeleteEnabled() }
        }

        attachHoverTracking(table)

        component = buildPanel()
    }

    fun refresh(all: List<SkillEntry>) {
        model.items = all.filter { it.type == type }
        ApplicationManager.getApplication().invokeLater { updateDeleteEnabled() }
    }

    /** Deletion needs a selection without bundled entries (the built-ins are protected). */
    private fun updateDeleteEnabled() {
        deleteButton.isEnabled = table.selectedRowCount > 0 && selectedEntries().none { it.bundled }
    }

    private fun buildPanel(): JComponent {
        val panel = JPanel(BorderLayout())
        panel.add(buildNorth(), BorderLayout.NORTH)
        panel.add(buildTablePanel(), BorderLayout.CENTER)
        return panel
    }

    private fun buildNorth(): JComponent {
        // 28px title row: a 13px regular line (16px) centered in 6px paddings;
        // the 8px above comes from the page's tab-row bottom margin, not here.
        val titleLabel = object : JBLabel(MyMessageBundle.message(type.sectionKey)) {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
                height = JBUI.scale(SECTION_TITLE_ROW_HEIGHT)
            }
        }.apply {
            font = JBUI.Fonts.label(13f)
            alignmentX = JPanel.LEFT_ALIGNMENT
        }
        val descLabel = JBLabel(MyMessageBundle.message(type.descriptionKey)).apply {
            font = JBUI.Fonts.label(12f)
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
        return JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(titleRow)
            add(descLabel)
            // 8px from the description to the table strip below.
            add(Box.createVerticalStrut(JBUI.scale(SECTION_BOTTOM_GAP)))
        }
    }

    private fun buildTablePanel(): JComponent {
        val tablePanel = JPanel(BorderLayout()).apply {
            border = javax.swing.BorderFactory.createMatteBorder(1, 1, 1, 1, JBColor.border())
        }
        val importButton =
            iconButton(AllIcons.General.Add, MyMessageBundle.message("skill.tooltip.import")) { importSkill() }
        val toolbarPanel = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = JBColor.namedColor("TableHeader.background", 0xF2F2F2)
            border = javax.swing.BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border())
            // 26×26 buttons on a 4px vertical pad (34px strip): the import
            // button leads 7px off the strip's left, the delete follows flush.
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(
                        TOOLBAR_BUTTON_VERTICAL_PAD,
                        TOOLBAR_BUTTON_LEFT_INSET,
                        TOOLBAR_BUTTON_VERTICAL_PAD,
                        0,
                    )
                    add(importButton)
                    add(deleteButton)
                },
                BorderLayout.WEST,
            )
        }
        val scrollPane = JScrollPane(table).apply {
            // The first skill row sits 4px under the toolbar strip.
            border = JBUI.Borders.emptyTop(FIRST_ROW_TOP_GAP)
        }
        tablePanel.add(toolbarPanel, BorderLayout.NORTH)
        tablePanel.add(scrollPane, BorderLayout.CENTER)
        return tablePanel
    }

    /**
     * Flat 26×26 icon button: keyboard-focusable with a focus ring, a hover
     * fill while enabled, the icon dimmed while disabled (the delete button
     * is selection-gated).
     */
    private fun iconButton(icon: Icon, tooltip: String, action: () -> Unit): JButton = object : JButton(icon) {
        init {
            toolTipText = tooltip
            // Accessible name via the getter: the Kotlin-visible `accessibleContext`
            // field is null until first access.
            getAccessibleContext().setAccessibleName(tooltip)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isContentAreaFilled = false
            isBorderPainted = false
            isOpaque = false
            // JButton ships with rollover disabled: without it the model never
            // reports isRollover and the hover fill below stays unreachable.
            isRolloverEnabled = true
            preferredSize = JBUI.size(TOOLBAR_BUTTON_SIZE)
            maximumSize = JBUI.size(TOOLBAR_BUTTON_SIZE)
            addActionListener { action() }
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            if (hasFocus()) {
                g2.color = JBColor.border()
                g2.draw(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, 6f, 6f))
            }
            // `model` is this button's ButtonModel (rollover/pressed drive the hover fill).
            if (isEnabled && (model.isRollover || model.isPressed)) {
                g2.color = HOVER_BACKGROUND
                g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, 6f, 6f))
            }
            if (!isEnabled) {
                g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, DISABLED_ALPHA)
            }
            super.paintComponent(g)
            if (!isEnabled) {
                g2.composite = AlphaComposite.SrcOver
            }
        }
    }

    /** Editor twin of [CheckboxRenderer]: same insets, so a click does not shift the toggle. */
    private fun toggleEditorComponent(): JCheckBox = JCheckBox().apply {
        border = JBUI.Borders.empty(TOGGLE_VERTICAL_INSET, TOGGLE_LEFT_INSET, TOGGLE_VERTICAL_INSET, TOGGLE_RIGHT_INSET)
    }

    private fun selectedEntries(): List<SkillEntry> = table.selectedRows.toList().mapNotNull { row ->
        model.items.getOrNull(table.convertRowIndexToModel(row))
    }

    private fun importSkill() {
        val typeName = MyMessageBundle.message(type.sectionKey)
        // chooseJars/chooseJarsAsFiles keep .zip sources visible on IDE 243 (folded into chooseFiles on 261).
        val descriptor = FileChooserDescriptor(true, true, true, true, false, false).apply {
            title = MyMessageBundle.message("skill.import.title", typeName)
            description = "Choose a Skill folder or .zip archive containing exactly one SKILL.md"
        }
        val initialFile = lastImportDir()
            ?: project.basePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }
            ?: LocalFileSystem.getInstance().findFileByPath(System.getProperty("user.home"))
        val virtualFile = FileChooser.chooseFile(descriptor, project, initialFile) ?: return
        rememberImportDir(virtualFile)
        val row = validatedRow(virtualFile, typeName) ?: return
        rows().add(row)
        onRowsChanged()
    }

    /** Validates the picked source (folder/zip, single SKILL.md, no duplicate); null = rejected with a dialog. */
    private fun validatedRow(virtualFile: VirtualFile, typeName: String): SkillEntry? {
        if (!virtualFile.isDirectory && !virtualFile.name.endsWith(".zip", ignoreCase = true)) {
            showImportError(
                "Please choose a Skill folder or .zip archive containing exactly one SKILL.md",
                typeName,
                Messages.getWarningIcon(),
            )
            return null
        }
        val sourcePath = Path.of(virtualFile.path)
        // Validate at selection time so Apply enables the moment the chooser closes.
        val preview = try {
            org.deveco.code.skill.SkillInstaller.preview(sourcePath)
        } catch (e: Exception) {
            showImportError(e.message ?: e.javaClass.simpleName, typeName, Messages.getErrorIcon())
            return null
        }
        // Duplicate check at selection time: a row in the table or already on disk.
        if (rows().any { it.name == preview.name } || SkillStore.targetExists(preview.name, type, project)) {
            showImportError(MyMessageBundle.message("skill.import.duplicate"), typeName, Messages.getWarningIcon())
            return null
        }
        return SkillEntry(preview.name, sourcePath, type, true, preview.description)
    }

    private fun showImportError(message: String?, typeName: String, icon: Icon) {
        Messages.showMessageDialog(message, MyMessageBundle.message("skill.import.title", typeName), icon)
    }

    /** Per-import memory (the platform store is shared and ignored by 261's native dialog). */
    private fun lastImportDir(): VirtualFile? {
        val path = PropertiesComponent.getInstance(project).getValue(LAST_IMPORT_DIR_KEY) ?: return null
        return LocalFileSystem.getInstance().findFileByPath(path)
    }

    /** Record at selection time: after a rejected pick the user continues browsing the same directory. */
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
            rows().removeAll(entries)
            onRowsChanged()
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

    private inner class SkillTableModel : AbstractTableModel() {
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
                val list = rows()
                val idx = list.indexOfFirst { it.name == entry.name }
                if (idx >= 0) {
                    list[idx] = list[idx].copy(enabled = value)
                }
                // Bypass the items setter: a full fireTableDataChanged clears the selection per toggle.
                itemsBacking = itemsBacking.mapIndexed { i, e -> if (i == row) e.copy(enabled = value) else e }
                fireTableRowsUpdated(row, row)
            }
        }
    }
}

/** A plain JCheckBox renders pixel-identically to the default Boolean editor. */
private class CheckboxRenderer :
    JCheckBox(),
    TableCellRenderer {
    init {
        isOpaque = true
        // The toggle sits 8px off the row left and 6px to the column's right
        // edge (design px, JBUI-scaled). The 2px vertical inset only feeds the
        // preferred size: the 261 expUI checkbox icon is 24px and centers over
        // the full 24px row, so the platform look (and the editor twin) stays.
        border = JBUI.Borders.empty(TOGGLE_VERTICAL_INSET, TOGGLE_LEFT_INSET, TOGGLE_VERTICAL_INSET, TOGGLE_RIGHT_INSET)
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
        // Left 0: the toggle's 6px right inset already spans the toggle-to-name gap.
        border = JBUI.Borders.empty(2, 0, 2, 8)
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
        // Tooltip shows the on-disk SKILL.md location so users can see where it was stored.
        nameLabel.toolTipText = entry.skillMdPath.toString().ifBlank { entry.name }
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

/** Dark-aware hover fallback (classic dark themes define no Table.hoverBackground key). */
private fun rowBackground(table: JTable, row: Int, isSelected: Boolean): java.awt.Color {
    val hoveredRow = table.getClientProperty("hoveredRow") as? Int ?: -1
    return when {
        isSelected -> table.selectionBackground
        row == hoveredRow -> JBColor.namedColor("Table.hoverBackground", JBColor(0xEDF5FC, 0x464A4D))
        else -> table.background
    }
}

private const val LAST_IMPORT_DIR_KEY = "deveco.code.skill.import.lastDir"
private const val SKILL_TABLE_ROW_HEIGHT = 24
private const val SKILL_TABLE_VISIBLE_ROWS = 5
private const val MAX_DESC_PREVIEW_LEN = 60
private const val SKILL_NAME_COLUMN_WIDTH = 400
private const val SKILL_TABLE_VIEWPORT_WIDTH = 600
private const val TOOLBAR_BUTTON_SIZE = 26
private const val TOOLBAR_BUTTON_VERTICAL_PAD = 4
private const val TOOLBAR_BUTTON_LEFT_INSET = 7
private const val FIRST_ROW_TOP_GAP = 4
private const val TOGGLE_VERTICAL_INSET = 2
private const val TOGGLE_LEFT_INSET = 8
private const val TOGGLE_RIGHT_INSET = 6
private const val DISABLED_ALPHA = 0.4f
private const val SECTION_TITLE_ROW_HEIGHT = 28
private const val SECTION_BOTTOM_GAP = 8

/** Dark-aware hover fallback (classic dark themes define no Table.hoverBackground key). */
private val HOVER_BACKGROUND = JBColor.namedColor("Table.hoverBackground", JBColor(0xEDF5FC, 0x464A4D))
