package org.deveco.code.session.ui.messages

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.EditPromptRestoreKind
import org.deveco.code.session.EditPromptRestorePreview
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.event.ActionEvent
import javax.swing.Action
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel

internal class EditPromptRestoreConfirmDialog(project: Project, private val preview: EditPromptRestorePreview) :
    DialogWrapper(project) {
    private var expanded = false

    private val bodyLabel = JBLabel().apply {
        verticalAlignment = JLabel.TOP
        alignmentX = Component.LEFT_ALIGNMENT
    }
    private val detailLink = ActionLink("") {
        toggleExpanded()
    }.apply {
        alignmentX = Component.LEFT_ALIGNMENT
        border = JBUI.Borders.emptyTop(6)
    }
    private val fileList = createFileList(preview.files)
    private val fileScroll = createFileScroll(fileList).apply {
        alignmentX = Component.LEFT_ALIGNMENT
    }

    private val continueAction = object : DialogWrapperAction(
        MyMessageBundle.message("session.edit.restore.continue"),
    ) {
        override fun doAction(e: ActionEvent) {
            close(OK_EXIT_CODE)
        }
    }

    private val cancelAction = object : DialogWrapperAction(
        MyMessageBundle.message("session.edit.cancel"),
    ) {
        override fun doAction(e: ActionEvent) {
            close(CANCEL_EXIT_CODE)
        }
    }

    init {
        title = MyMessageBundle.message("session.edit.restore.title")
        val primary = if (preview.kind == EditPromptRestoreKind.RESTORE) continueAction else cancelAction
        primary.putValue(DialogWrapper.DEFAULT_ACTION, true)
        init()
        setResizable(false)
    }

    override fun getPreferredFocusedComponent(): JComponent? {
        val primary = if (preview.kind == EditPromptRestoreKind.RESTORE) continueAction else cancelAction
        return getButton(primary) ?: super.getPreferredFocusedComponent()
    }

    override fun createCenterPanel(): JComponent {
        updateExpandedContent()
        val icon = JBLabel(AllIcons.General.QuestionDialog)
        val titleLabel = JBLabel(MyMessageBundle.message("session.edit.restore.title")).apply {
            font = UIUtil.getLabelFont().deriveFont(Font.BOLD, 15f)
        }
        val header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            add(icon, BorderLayout.WEST)
            add(titleLabel, BorderLayout.CENTER)
        }
        val content = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.emptyTop(10)
            add(bodyLabel)
            add(fileScroll)
            add(detailLink)
        }
        val contentInset = icon.preferredSize.width + JBUI.scale(8)
        val root = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 8)
            add(header, BorderLayout.NORTH)
            add(
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.emptyLeft(contentInset)
                    add(content, BorderLayout.CENTER)
                },
                BorderLayout.CENTER,
            )
        }
        return root
    }

    override fun createActions(): Array<Action> = if (preview.kind == EditPromptRestoreKind.RESTORE) {
        arrayOf(cancelAction, continueAction)
    } else {
        arrayOf(continueAction, cancelAction)
    }

    private fun toggleExpanded() {
        expanded = !expanded
        updateExpandedContent()
        pack()
    }

    private fun updateExpandedContent() {
        val restore = preview.kind == EditPromptRestoreKind.RESTORE
        val bodyKey = when {
            restore && expanded -> "session.edit.restore.body.restore.expanded"
            restore -> "session.edit.restore.body.restore"
            expanded -> "session.edit.restore.body.blocked.expanded"
            else -> "session.edit.restore.body.blocked"
        }
        bodyLabel.text = wrapHtml(MyMessageBundle.message(bodyKey))
        val hasFiles = preview.files.isNotEmpty()
        detailLink.isVisible = hasFiles
        detailLink.text = MyMessageBundle.message(
            if (expanded) "session.edit.restore.collapse" else "session.edit.restore.view",
        )
        fileScroll.isVisible = expanded && hasFiles
        fileList.clearSelection()
        contentPane?.revalidate()
        contentPane?.repaint()
    }

    private fun createFileList(files: List<String>): JList<String> = JList(files.toTypedArray()).apply {
        val rowHeight = JBUI.scale(21)
        isFocusable = false
        isOpaque = false
        selectionBackground = Color(0, 0, 0, 0)
        selectionForeground = UIUtil.getLabelForeground()
        fixedCellHeight = rowHeight
        visibleRowCount = files.size.coerceAtMost(10)
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = FilePathRenderer()
        toolTipText = ""
    }.also { list ->
        list.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: java.awt.event.MouseEvent) {
                val index = list.locationToIndex(e.point)
                list.toolTipText = if (index >= 0) list.model.getElementAt(index) else null
            }
        })
    }

    private fun createFileScroll(list: JList<String>): JBScrollPane = JBScrollPane(list).apply {
        val rows = preview.files.size.coerceAtMost(10)
        val topGap = JBUI.scale(8)
        val height = list.fixedCellHeight * rows + topGap
        preferredSize = Dimension(JBUI.scale(360), height)
        maximumSize = Dimension(JBUI.scale(360), height)
        border = JBUI.Borders.emptyTop(topGap)
        isOpaque = false
        viewport.isOpaque = false
        horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        verticalScrollBarPolicy = JBScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
        verticalScrollBar.unitIncrement = list.fixedCellHeight
        horizontalScrollBar.unitIncrement = list.fixedCellHeight
    }

    private class FilePathRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(
            list: JList<*>?,
            value: Any?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean,
        ): Component {
            val label = super.getListCellRendererComponent(
                list,
                value,
                index,
                false,
                false,
            ) as JLabel
            val path = value as? String ?: ""
            label.text = path
            label.icon = fileIcon(path)
            label.iconTextGap = JBUI.scale(6)
            label.border = JBUI.Borders.emptyRight(4)
            label.isOpaque = false
            label.foreground = UIUtil.getLabelForeground()
            return label
        }

        private fun fileIcon(path: String): Icon {
            val name = path.substringAfterLast('/')
            val fileType = FileTypeManager.getInstance().getFileTypeByFileName(name)
            return fileType.icon ?: AllIcons.FileTypes.Text
        }
    }

    private fun wrapHtml(text: String): String = "<html><body style='width: 286px'>$text</body></html>"
}
