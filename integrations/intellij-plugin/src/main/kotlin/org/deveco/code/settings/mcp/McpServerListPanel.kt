package org.deveco.code.settings.mcp

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import org.deveco.code.MyMessageBundle
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import javax.swing.Box
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.border.EmptyBorder
import javax.swing.event.ListSelectionListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellEditor
import javax.swing.table.TableCellRenderer

/**
 * Left server list, design doc FR-1 + appendix A: toolbar (+ − ✎ ⟳) above a
 * card table (letter avatar, name, status dot, second-line status text,
 * trailing enable checkbox). Same-name-overridden rows render read-only with
 * a marker; the checkbox column shows the staged intent (§5).
 */
internal class McpServerListPanel(private val callbacks: Callbacks) {

    interface Callbacks {
        fun onAdd()
        fun onEdit(name: String)
        fun onDelete(name: String)
        fun onRetry(name: String)
        fun onToggleStagedEnabled(name: String, enabled: Boolean)
        fun onSelectionChanged(name: String?)
        fun onAddFromEmptyState()
        fun listRows(): List<McpRow>
        fun emptyStateMessage(): String?
        fun showEmptyAddPanel(): Boolean
        fun canOperate(): Boolean
        fun hasPendingIntent(name: String): Boolean
    }

    private val model = McpRowTableModel()
    private val emptyLabel = JBLabel().apply {
        horizontalAlignment = SwingConstants.CENTER
        border = EmptyBorder(20, 8, 20, 8)
        foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
    }

    // UCD: "暂无工具 / 去添加" stacked two lines, the action as a blue link
    // (same treatment as the product settings pages).
    private val emptyAddPanel = JPanel().apply {
        layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
        isOpaque = false
        val title = JBLabel(MyMessageBundle.message("settings.mcp.empty.title")).apply {
            alignmentX = java.awt.Component.CENTER_ALIGNMENT
            horizontalAlignment = SwingConstants.CENTER
            foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
        }
        val add = JBLabel(MyMessageBundle.message("settings.mcp.empty.action")).apply {
            alignmentX = java.awt.Component.CENTER_ALIGNMENT
            horizontalAlignment = SwingConstants.CENTER
            foreground = McpStatuses.LINK
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) = callbacks.onAddFromEmptyState()
            })
        }
        add(javax.swing.Box.createVerticalGlue())
        add(title)
        add(javax.swing.Box.createVerticalStrut(6))
        add(add)
        add(javax.swing.Box.createVerticalGlue())
    }
    private val scrollPane = JScrollPane().apply {
        border = EmptyBorder(0, 0, 0, 0)
        verticalScrollBarPolicy = JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
    }
    private lateinit var toolbar: ActionToolbar

    private val table: JTable = JTable(model).apply {
        rowHeight = ROW_HEIGHT
        setShowGrid(false)
        intercellSpacing = Dimension(0, 0)
        tableHeader.isVisible = false
        selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        background = JBColor.namedColor("Panel.background", 0xFFFFFF)
        columnModel.getColumn(0).cellRenderer = CardRenderer()
        columnModel.getColumn(0).preferredWidth = CARD_COLUMN_WIDTH
        columnModel.getColumn(1).cellRenderer = CheckboxRenderer()
        columnModel.getColumn(1).cellEditor = McpCheckboxEditor()
        columnModel.getColumn(1).preferredWidth = CHECKBOX_COLUMN_WIDTH
        columnModel.getColumn(1).minWidth = CHECKBOX_COLUMN_WIDTH
        columnModel.getColumn(1).maxWidth = CHECKBOX_COLUMN_WIDTH
    }

    var selectedName: String? = null
        private set

    val component: JComponent = buildPanel()

    init {
        table.selectionModel.addListSelectionListener(
            ListSelectionListener {
                // Model swaps clear the selection before it is restored; those
                // synthetic transitions must not be reported as user choices.
                if (!it.valueIsAdjusting && !suppressSelectionEvents) {
                    val row = selectedRow()
                    if (row?.name != selectedName) {
                        selectedName = row?.name
                        callbacks.onSelectionChanged(selectedName)
                    }
                    updateToolbar()
                }
            },
        )
        attachHoverTracking(table)
        refresh()
    }

    private var suppressSelectionEvents = false

    fun refresh() {
        val rows = callbacks.listRows()
        updateEmptyState()
        updateToolbar()
        // Nothing visible changed — skip the table model event entirely: it
        // cleared the selection each poll, which flipped the detail panel back
        // to the first row (selection restore) and made the tool list flicker.
        if (model.items == rows) return
        suppressSelectionEvents = true
        try {
            // Only the model swap is guarded: it fires a spurious "selection
            // cleared" event that must not reach the listener. The selection
            // RESTORE below runs unguarded — its event is a real state change
            // (e.g. first row auto-selected after load) and suppressing it left
            // the detail panel stuck on "no selection".
            model.items = rows
        } finally {
            suppressSelectionEvents = false
        }
        // Keep the selection pointing at the same server across reloads (§13.3).
        val toSelect = rows.indexOfFirst { it.name == selectedName }.takeIf { it >= 0 }
            ?: rows.indexOfFirst { !it.overridden }.takeIf { it >= 0 }
        if (toSelect != null) {
            table.setRowSelectionInterval(toSelect, toSelect)
        } else {
            table.clearSelection()
            if (selectedName != null) {
                selectedName = null
                callbacks.onSelectionChanged(null)
            }
        }
    }

    fun updateActions() = updateToolbar()

    /** Apply busy gate: block row selection and checkbox editing while a
     *  submit batch is in flight (model-page busy-state pattern). */
    fun setBusy(busy: Boolean) {
        table.isEnabled = !busy
    }

    private fun selectedRow(): McpRow? = table.selectedRow.takeIf { it >= 0 }?.let { model.items.getOrNull(it) }

    private fun selectionOperable(): Boolean {
        val row = selectedRow() ?: return false
        return callbacks.canOperate() && !row.overridden && !row.pendingToggle
    }

    private fun canRetrySelection(): Boolean {
        val row = selectedRow() ?: return false
        return callbacks.canOperate() && !row.overridden &&
            row.enabled && !callbacks.hasPendingIntent(row.name) && !row.connecting
    }

    private fun updateToolbar() {
        toolbar.updateActionsImmediately()
    }

    private fun updateEmptyState() {
        val message = callbacks.emptyStateMessage()
        val currentView = scrollPane.viewport.view
        when {
            callbacks.showEmptyAddPanel() -> if (currentView !== emptyAddPanel) {
                scrollPane.setViewportView(emptyAddPanel)
            }

            message != null -> {
                if (emptyLabel.text != message) emptyLabel.text = message
                if (currentView !== emptyLabel) scrollPane.setViewportView(emptyLabel)
            }

            else -> if (currentView !== table) scrollPane.setViewportView(table)
        }
    }

    private fun buildPanel(): JComponent {
        val panel = JPanel(BorderLayout()).apply {
            preferredSize = Dimension(LIST_WIDTH, 0)
            border = JBUI.Borders.customLine(JBColor.border(), 1)
        }
        val addAction = makeAction(AllIcons.General.Add, "settings.mcp.tooltip.add", { callbacks.canOperate() }) {
            callbacks.onAdd()
        }
        val deleteAction = makeAction(
            AllIcons.General.Remove,
            "settings.mcp.tooltip.delete",
            { selectionOperable() },
        ) { selectedRow()?.let { callbacks.onDelete(it.name) } }
        val editAction = makeAction(
            AllIcons.Actions.Edit,
            "settings.mcp.tooltip.edit",
            { selectionOperable() },
        ) { selectedRow()?.let { callbacks.onEdit(it.name) } }
        val retryAction = makeAction(
            AllIcons.Actions.Refresh,
            "settings.mcp.tooltip.retry",
            { canRetrySelection() },
        ) { selectedRow()?.let { callbacks.onRetry(it.name) } }
        toolbar = ActionManager.getInstance().createActionToolbar(
            "mcpServerToolbar",
            DefaultActionGroup(addAction, deleteAction, editAction, retryAction),
            true,
        )
        val toolbarPanel = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = JBColor.namedColor("TableHeader.background", 0xF2F2F2)
            border = JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0)
            add(toolbar.component, BorderLayout.WEST)
        }
        toolbar.targetComponent = panel
        panel.add(toolbarPanel, BorderLayout.NORTH)
        panel.add(scrollPane, BorderLayout.CENTER)
        return panel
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

    private inner class McpRowTableModel : AbstractTableModel() {
        var items: List<McpRow> = emptyList()
            set(value) {
                field = value
                fireTableDataChanged()
            }

        override fun getRowCount(): Int = items.size
        override fun getColumnCount(): Int = 2
        override fun getColumnName(column: Int): String = ""
        override fun isCellEditable(row: Int, col: Int): Boolean = col == 1

        override fun getValueAt(row: Int, col: Int): Any = when (col) {
            0 -> items[row]
            else -> items[row].checkboxSelected
        }

        override fun getColumnClass(col: Int): Class<*> = when (col) {
            1 -> java.lang.Boolean::class.java
            else -> Any::class.java
        }
    }

    /** UCD card: 28px letter avatar (stable hash color) + name + dot + second line. */
    private inner class CardRenderer :
        JPanel(BorderLayout()),
        TableCellRenderer {
        private val iconLabel = JLabel().apply {
            horizontalAlignment = SwingConstants.CENTER
            verticalAlignment = SwingConstants.TOP
            preferredSize = Dimension(32, 32)
        }
        private val nameLabel = JBLabel().apply { font = font.deriveFont(Font.BOLD, 13f) }
        private val dotLabel = JLabel()
        private val statusLabel = JBLabel().apply {
            font = font.deriveFont(11f)
            foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
        }

        init {
            isOpaque = true
            // UCD: avatar slot 32×32 at 8px from the card's top and left.
            border = EmptyBorder(8, 8, 6, 8)
            add(iconLabel, BorderLayout.WEST)
            val nameRow = JPanel().apply {
                isOpaque = false
                layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
                add(nameLabel)
                add(Box.createHorizontalStrut(6))
                add(dotLabel)
                add(Box.createHorizontalGlue())
            }
            val text = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = EmptyBorder(0, 8, 0, 0)
                // BorderLayout keeps both lines flush-left: BoxLayout centers
                // children horizontally via the default 0.5 alignmentX.
                add(nameRow, BorderLayout.NORTH)
                add(statusLabel, BorderLayout.CENTER)
            }
            add(text, BorderLayout.CENTER)
        }

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component {
            val entry = value as? McpRow ?: return this
            nameLabel.text = entry.name
            iconLabel.icon = LetterAvatar(entry.name)
            statusLabel.text = if (entry.overridden) {
                MyMessageBundle.message("settings.mcp.override.marker")
            } else {
                entry.statusText()
            }
            dotLabel.icon = when {
                entry.connecting -> null
                entry.connected -> themedIcon("mcp-connect-success")
                entry.failedLike -> themedIcon("mcp-connect-fail")
                else -> null
            }
            background = rowBackground(table, row, isSelected)
            nameLabel.foreground = if (isSelected) table.selectionForeground else JBColor.foreground()
            return this
        }
    }

    private inner class CheckboxRenderer :
        JPanel(BorderLayout()),
        TableCellRenderer {
        private val cb = javax.swing.JCheckBox().apply {
            isOpaque = false
            isFocusable = false
        }

        init {
            isOpaque = true
            add(cb, BorderLayout.CENTER)
        }

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component {
            val entry = model.items.getOrNull(row)
            cb.isSelected = value as? Boolean ?: false
            cb.isEnabled = entry != null && !entry.overridden && !entry.connecting
            background = rowBackground(table, row, isSelected)
            return this
        }
    }

    /** Checkbox column editor: routes the click into the staging map (§5). */
    private inner class McpCheckboxEditor :
        javax.swing.AbstractCellEditor(),
        TableCellEditor {
        private val cb = javax.swing.JCheckBox().apply {
            isOpaque = true
            isFocusable = false
            horizontalAlignment = SwingConstants.CENTER
        }
        private var row = -1

        init {
            cb.addActionListener { stopCellEditing() }
        }

        override fun getTableCellEditorComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            row: Int,
            column: Int,
        ): Component {
            this.row = row
            cb.isSelected = value as? Boolean ?: false
            val entry = model.items.getOrNull(row)
            cb.isEnabled = entry != null && !entry.overridden && !entry.connecting
            cb.background = table.selectionBackground
            return cb
        }

        override fun getCellEditorValue(): Any = cb.isSelected

        override fun stopCellEditing(): Boolean {
            val entry = model.items.getOrNull(row)
            if (entry != null && cb.isEnabled) {
                callbacks.onToggleStagedEnabled(entry.name, cb.isSelected)
            }
            return super.stopCellEditing()
        }
    }

    private fun rowBackground(table: JTable, row: Int, isSelected: Boolean): Color = when {
        isSelected -> table.selectionBackground

        row == (table.getClientProperty("hoveredRow") as? Int ?: -1) ->
            JBColor.namedColor("Table.hoverBackground", 0xEDF3FF)

        else -> table.background
    }

    /** Design status-dot assets (16×16, r=3 circle), picked per theme. */
    private fun themedIcon(base: String): Icon = IconLoader.getIcon(
        if (JBColor.isBright()) "icons/$base-light.svg" else "icons/$base-dark.svg",
        McpServerListPanel::class.java,
    )

    private companion object {
        private const val ROW_HEIGHT = 60
        private const val CARD_COLUMN_WIDTH = 200
        private const val CHECKBOX_COLUMN_WIDTH = 36
        private const val LIST_WIDTH = 240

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
