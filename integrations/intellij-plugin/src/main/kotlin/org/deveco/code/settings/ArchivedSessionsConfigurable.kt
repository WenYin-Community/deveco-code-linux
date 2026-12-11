package org.deveco.code.settings

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.ThreeStateCheckBox
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.FavoriteRecord
import org.deveco.code.session.SESSION_REFRESH_TOPIC
import org.deveco.code.session.SessionControllerRegistry
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.editor.SessionVirtualFile
import org.deveco.code.session.panel.SideChatControllers
import org.deveco.code.util.runInEdt
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSeparator
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.border.EmptyBorder
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer

class ArchivedSessionsConfigurable(private val project: Project) : Configurable {
    private val log = Logger.getInstance(ArchivedSessionsConfigurable::class.java)
    private val tableModel = ArchivedTableModel()
    private val mainPanel: JPanel = JPanel(BorderLayout())
    private lateinit var toolbar: ActionToolbar
    private lateinit var selectAllRow: JPanel
    private val pendingActions = mutableMapOf<String, PendingAction>()
    private val checkedIds = mutableSetOf<String>()
    private val table: JTable = JTable(tableModel).apply {
        rowHeight = 28
        autoCreateRowSorter = true
        setShowGrid(false)
        intercellSpacing = Dimension(0, 0)
        // Stretch over the whole viewport so the area below the last row is
        // painted with the table background instead of showing the scroll
        // pane/panel background through (visible in light themes).
        fillsViewportHeight = true
        columnModel.getColumn(0).apply {
            cellRenderer = CheckColumnRenderer()
            preferredWidth = CHECK_COLUMN_WIDTH
            minWidth = CHECK_COLUMN_WIDTH
            maxWidth = CHECK_COLUMN_WIDTH
        }
        columnModel.getColumn(1).preferredWidth = 520
        columnModel.getColumn(1).cellRenderer = ArchivedCellRenderer()
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        tableHeader.isVisible = false
        // Clicking anywhere in a row toggles its checkbox; the check column is
        // render-only (isCellEditable=false), so no default editor competes
        // with this handler.
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.isPopupTrigger) return
                val row = rowAtPoint(e.point)
                if (row < 0) return
                toggleChecked(convertRowIndexToModel(row))
            }
        })
    }

    // Select-all tri-state checkbox for the archived rows, mirroring the row
    // checkboxes: checkmark when every row is checked, empty when none, and
    // the platform indeterminate dash for partial selection. The third state
    // is display-only — user clicks always mean "all on" or "all off". The
    // caption lives on a separate JLabel so the bare box can be centered in a
    // cell matching the table's check column (see selectAllRow); centering a
    // box+text checkbox by a fixed inset drifts right of the row boxes on
    // high-DPI, where the icon scales but the inset does not.
    private val selectAllCheckBox = ThreeStateCheckBox(
        "",
        ThreeStateCheckBox.State.NOT_SELECTED,
    ).apply {
        isThirdStateEnabled = false
        isOpaque = false
        horizontalAlignment = SwingConstants.CENTER
        border = EmptyBorder(0, 0, 0, 0)
        addActionListener { applySelectAllState() }
    }
    private val selectAllLabel = JLabel(MyMessageBundle.message("archived.select.all")).apply {
        isOpaque = false
        border = EmptyBorder(0, 2, 0, 6)
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || !selectAllCheckBox.isEnabled) return
                selectAllCheckBox.state =
                    if (selectAllCheckBox.state == ThreeStateCheckBox.State.SELECTED) {
                        ThreeStateCheckBox.State.NOT_SELECTED
                    } else {
                        ThreeStateCheckBox.State.SELECTED
                    }
                applySelectAllState()
            }
        })
    }
    private val emptyLabel = JBLabel(MyMessageBundle.message("archived.empty")).apply {
        foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
        horizontalAlignment = JLabel.CENTER
        border = EmptyBorder(20, 0, 20, 0)
    }
    private val scrollPane = JScrollPane(table).apply { border = EmptyBorder(0, 0, 0, 0) }

    override fun getDisplayName(): String = MyMessageBundle.message("settings.archived.displayName")

    override fun createComponent(): JComponent {
        mainPanel.removeAll()
        val north = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
        }
        val titleLabel = JBLabel(MyMessageBundle.message("archived.title")).apply {
            font = font.deriveFont(Font.BOLD, 14f)
            border = EmptyBorder(0, 0, 2, 0)
            alignmentX = JPanel.LEFT_ALIGNMENT
        }
        val descLabel = JBLabel(MyMessageBundle.message("archived.description")).apply {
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
                insets = Insets(0, 0, 0, 8)
            }
            gbc.gridx = 0
            add(titleLabel, gbc)
            gbc.fill = GridBagConstraints.HORIZONTAL
            gbc.weightx = 1.0
            gbc.insets = Insets(0, 0, 0, 0)
            gbc.gridx = 1
            add(JSeparator(), gbc)
        }
        north.add(titleRow)
        north.add(descLabel)
        north.add(Box.createVerticalStrut(4))
        mainPanel.add(north, BorderLayout.NORTH)

        val restoreAction =
            makeAction(::restoreIcon, "archived.restore", {
                checkedIds.isNotEmpty()
            }) { markPending(PendingAction.RESTORE) }
        val deleteAction =
            makeAction({ AllIcons.General.Remove }, "archived.delete", {
                checkedIds.isNotEmpty()
            }) { markPending(PendingAction.DELETE) }
        toolbar = ActionManager.getInstance().createActionToolbar(
            "archivedToolbar",
            DefaultActionGroup().apply {
                add(restoreAction)
                add(deleteAction)
            },
            true,
        )
        toolbar.targetComponent = mainPanel
        val toolbarPanel = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = JBColor.namedColor("TableHeader.background", 0xF2F2F2)
            border = BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border())
            // An opaque ActionToolbar paints its own Panel.background, which
            // shows as a differently-colored block beside the buttons.
            toolbar.component.isOpaque = false
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                    isOpaque = false
                    add(toolbar.component)
                },
                BorderLayout.WEST,
            )
        }
        // Select-all is separated from the restore/delete buttons and lives with
        // the rows it controls: a header line at the top of the list section,
        // painted with the table background and with no divider so it reads as
        // part of the list. Hidden entirely when nothing is archived (reload()).
        // The bare box sits in a cell exactly CHECK_COLUMN_WIDTH wide and is
        // centered — identical to CheckColumnRenderer's row boxes — so the two
        // columns line up at any DPI; the caption follows in the next cell.
        selectAllRow = JPanel(GridBagLayout()).apply {
            isOpaque = true
            background = table.background
            val gbc = GridBagConstraints().apply {
                gridy = 0
                anchor = GridBagConstraints.WEST
                fill = GridBagConstraints.NONE
            }
            gbc.gridx = 0
            gbc.weightx = 0.0
            add(
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    preferredSize = Dimension(CHECK_COLUMN_WIDTH, selectAllCheckBox.preferredSize.height)
                    add(selectAllCheckBox, BorderLayout.CENTER)
                },
                gbc,
            )
            gbc.gridx = 1
            gbc.weightx = 1.0
            add(selectAllLabel, gbc)
        }
        val listSection = JPanel(BorderLayout()).apply {
            add(selectAllRow, BorderLayout.NORTH)
            add(scrollPane, BorderLayout.CENTER)
        }
        val tablePanel = JPanel(BorderLayout()).apply {
            border = BorderFactory.createMatteBorder(1, 1, 1, 1, JBColor.border())
            add(toolbarPanel, BorderLayout.NORTH)
            add(listSection, BorderLayout.CENTER)
        }
        mainPanel.add(tablePanel, BorderLayout.CENTER)

        reload()
        return mainPanel
    }

    private fun toggleChecked(modelRow: Int) {
        val rec = tableModel.items.getOrNull(modelRow) ?: return
        if (!checkedIds.remove(rec.sessionId)) checkedIds.add(rec.sessionId)
        refreshCheckedUi()
    }

    private fun refreshCheckedUi() {
        tableModel.fireTableDataChanged()
        updateSelectAll()
        toolbar.updateActionsImmediately()
    }

    private fun updateSelectAll() {
        val total = tableModel.items.size
        val checked = tableModel.items.count { it.sessionId in checkedIds }
        selectAllCheckBox.isEnabled = total > 0
        selectAllCheckBox.state = when {
            total == 0 || checked == 0 -> ThreeStateCheckBox.State.NOT_SELECTED
            checked == total -> ThreeStateCheckBox.State.SELECTED
            else -> ThreeStateCheckBox.State.DONT_CARE
        }
    }

    // Shared by the box's own action listener and the caption label's click, so
    // both drive selection from the checkbox's resulting state.
    private fun applySelectAllState() {
        when (selectAllCheckBox.state) {
            ThreeStateCheckBox.State.SELECTED -> checkedIds.addAll(tableModel.items.map { it.sessionId })
            else -> checkedIds.clear()
        }
        refreshCheckedUi()
    }

    private fun markPending(action: PendingAction) {
        val records = tableModel.items.filter { it.sessionId in checkedIds }
        if (records.isEmpty()) return
        for (rec in records) pendingActions[rec.sessionId] = action
        checkedIds.clear()
        refreshCheckedUi()
    }

    override fun isModified(): Boolean = pendingActions.isNotEmpty()

    override fun apply() {
        val actions = pendingActions.toMap()
        pendingActions.clear()
        tableModel.fireTableDataChanged()
        if (actions.isEmpty()) return
        ApplicationManager.getApplication().executeOnPooledThread {
            for ((sessionId, action) in actions) {
                try {
                    when (action) {
                        PendingAction.RESTORE -> {
                            // Let unarchive failures propagate — the outer catch
                            // surfaces them and only updates local state on
                            // success below. Wrapping this in runCatching (the old
                            // code) swallowed network/5xx errors so the local
                            // archive record was removed even though the server
                            // was still archived, making the UI show "restored"
                            // while the session stayed unreachable.
                            project.getService(AcpClientService::class.java).unarchiveSession(sessionId)
                            SessionStorage.unarchive(project, sessionId)
                        }

                        PendingAction.DELETE -> {
                            project.getService(AcpClientService::class.java).deleteSession(sessionId)
                            SessionStorage.deleteLocalSession(project, sessionId)
                            closeEditor(sessionId)
                        }
                    }
                } catch (e: Exception) {
                    log.warn("apply failed for $sessionId ($action)", e)
                    if (e.message?.contains("404") == true) {
                        SessionStorage.deleteLocalSession(project, sessionId)
                        closeEditor(sessionId)
                    } else {
                        project.runInEdt {
                            Messages.showErrorDialog(
                                project,
                                MyMessageBundle.message("archived.apply.failed"),
                                MyMessageBundle.message("settings.archived.displayName"),
                            )
                        }
                    }
                }
            }
            publishRefresh()
            project.runInEdt { reload() }
        }
    }

    override fun reset() {
        pendingActions.clear()
        reload()
    }

    private fun closeEditor(sessionId: String) {
        project.runInEdt {
            val mgr = FileEditorManager.getInstance(project)
            mgr.openFiles.filterIsInstance<SessionVirtualFile>()
                .filter { it.sessionId == sessionId }
                .forEach { mgr.closeFile(it) }
            // Permanently deleted here; drop any cached controller so it is not re-attached.
            SessionControllerRegistry.getInstance(project).evict(sessionId)
            project.getService(SideChatControllers::class.java)?.closeOwner(sessionId)
        }
    }

    private fun publishRefresh() {
        project.messageBus.syncPublisher(SESSION_REFRESH_TOPIC).onSessionsChanged()
    }

    private fun reload() {
        val records = SessionStorage.archived(project).values
            .sortedByDescending { it.archivedAt ?: 0L }
        tableModel.items = records
        checkedIds.clear()
        scrollPane.setViewportView(if (records.isEmpty()) emptyLabel else table)
        // Hide the whole select-all header when there is nothing to select.
        selectAllRow.isVisible = records.isNotEmpty()
        selectAllRow.parent?.revalidate()
        updateSelectAll()
        ApplicationManager.getApplication().invokeLater { toolbar.updateActionsImmediately() }
    }

    private fun makeAction(
        iconProvider: () -> Icon?,
        tooltipKey: String,
        enabledCheck: () -> Boolean,
        action: () -> Unit,
    ): AnAction = object : AnAction() {
        init {
            templatePresentation.icon = iconProvider()
            templatePresentation.text = MyMessageBundle.message(tooltipKey)
            templatePresentation.description = MyMessageBundle.message(tooltipKey)
        }
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
        override fun actionPerformed(e: AnActionEvent) = action()
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = enabledCheck()
            // Re-resolved on every update so the icon follows dark/light theme switches.
            iconProvider()?.let { e.presentation.icon = it }
        }
    }

    // archived-restore-dark.svg is the design export as delivered (white glyph =
    // dark theme); the light twin differs only in the path fill color. Keep the
    // two files in sync when the design glyph changes.
    private fun restoreIcon(): Icon {
        val bg = JBColor.background()
        val brightness = (bg.red * 0.299 + bg.green * 0.587 + bg.blue * 0.114) / 255.0
        val variant = if (brightness < 0.5) "dark" else "light"
        return IconLoader.getIcon("/icons/archived-restore-$variant.svg", ArchivedSessionsConfigurable::class.java)
    }

    private inner class ArchivedTableModel : AbstractTableModel() {
        var items: List<FavoriteRecord> = emptyList()
        override fun getRowCount(): Int = items.size
        override fun getColumnCount(): Int = 2
        override fun getColumnName(c: Int): String = ""
        override fun getValueAt(r: Int, c: Int): Any = when (c) {
            0 -> items[r].sessionId in checkedIds
            else -> items[r]
        }
        override fun getColumnClass(c: Int): Class<*> = when (c) {
            0 -> java.lang.Boolean::class.java
            else -> Any::class.java
        }

        // Toggling goes through the table-wide mouse handler instead of cell
        // editing, so a click anywhere in the row flips the checkbox.
        override fun isCellEditable(r: Int, c: Int): Boolean = false
    }

    private enum class PendingAction { RESTORE, DELETE }

    private class CheckColumnRenderer :
        JPanel(BorderLayout()),
        TableCellRenderer {
        private val cb = JCheckBox().apply {
            isOpaque = false
            horizontalAlignment = SwingConstants.CENTER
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
            cb.isSelected = value as? Boolean ?: false
            background = if (isSelected) table.selectionBackground else table.background
            cb.background = background
            return this
        }
    }

    private companion object {
        const val CHECK_COLUMN_WIDTH = 32
    }

    private inner class ArchivedCellRenderer :
        JPanel(GridBagLayout()),
        TableCellRenderer {
        private val titleLabel = JBLabel()
        private val timeLabel = JBLabel()
        private val pendingLabel = JBLabel()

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
            add(titleLabel, gbc)
            gbc.gridx = 1
            add(Box.createHorizontalStrut(8), gbc)
            gbc.weightx = 1.0
            gbc.gridx = 2
            add(timeLabel, gbc)
            gbc.gridx = 3
            add(Box.createHorizontalStrut(10), gbc)
            gbc.weightx = 0.0
            gbc.gridx = 4
            add(pendingLabel, gbc)
        }

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component {
            val rec = value as? FavoriteRecord ?: return this
            titleLabel.text = rec.title?.takeIf { it.isNotBlank() } ?: rec.sessionId
            timeLabel.text = formatTime(rec.updatedAt)
            val pending = pendingActions[rec.sessionId]
            pendingLabel.text = when (pending) {
                PendingAction.RESTORE -> MyMessageBundle.message("archived.pending.restore")
                PendingAction.DELETE -> MyMessageBundle.message("archived.pending.delete")
                null -> ""
            }
            if (isSelected) {
                background = table.selectionBackground
                titleLabel.foreground = table.selectionForeground
                timeLabel.foreground = table.selectionForeground
                pendingLabel.foreground = table.selectionForeground
            } else {
                background = table.background
                titleLabel.foreground = JBColor.foreground()
                timeLabel.foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
                pendingLabel.foreground = if (pending == PendingAction.DELETE) {
                    JBColor.RED
                } else {
                    JBColor.namedColor("Label.infoForeground", 0x6C707E)
                }
            }
            return this
        }

        private fun formatTime(iso: String?): String {
            if (iso.isNullOrBlank()) return ""
            return try {
                val instant = java.time.Instant.parse(iso)
                java.time.LocalDateTime.ofInstant(instant, java.time.ZoneId.systemDefault())
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd"))
            } catch (_: Exception) {
                iso
            }
        }
    }
}
