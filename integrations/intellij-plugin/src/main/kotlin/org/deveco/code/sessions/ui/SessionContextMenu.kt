package org.deveco.code.sessions.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionSortMode
import org.deveco.code.session.SessionTitlePolicy
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.KeyboardFocusManager
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Window
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.MenuSelectionManager
import javax.swing.SwingUtilities
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

internal fun isEmptyConversation(title: String?): Boolean =
    SessionTitlePolicy.isUntitled(title) || title.orEmpty().startsWith("New session", ignoreCase = true)

internal data class SessionContextActions(
    val onRename: () -> Unit,
    val onStopAndDelete: () -> Unit,
    val onDelete: () -> Unit,
    val onArchive: () -> Unit,
    val onTogglePinned: () -> Unit,
    val onMultiSelect: () -> Unit,
)

internal fun showNativeSessionContextMenu(
    isRunning: Boolean,
    pinned: Boolean,
    isEmpty: Boolean,
    host: JComponent? = null,
    anchor: Point? = null,
    actions: SessionContextActions,
    onDismiss: () -> Unit,
) {
    val group = DefaultActionGroup().apply {
        if (isEmpty) {
            add(SimpleAction(MyMessageBundle.message("session.menu.delete"), AllIcons.General.Delete, actions.onDelete))
        } else {
            add(SimpleAction(MyMessageBundle.message("session.menu.rename"), AllIcons.Actions.Edit, actions.onRename))
            add(
                SimpleAction(
                    if (pinned) {
                        MyMessageBundle.message("session.menu.unpin")
                    } else {
                        MyMessageBundle.message("session.menu.pin")
                    },
                    if (pinned) AllIcons.General.PinSelected else AllIcons.General.Pin,
                    actions.onTogglePinned,
                ),
            )
            add(
                SimpleAction(
                    if (isRunning) {
                        MyMessageBundle.message("session.menu.stopAndDelete")
                    } else {
                        MyMessageBundle.message("session.menu.archive")
                    },
                    if (isRunning) AllIcons.General.Delete else menuIcon("session-archive"),
                    if (isRunning) actions.onStopAndDelete else actions.onArchive,
                ),
            )
            if (!isRunning) {
                add(
                    SimpleAction(
                        MyMessageBundle.message("session.menu.delete"),
                        AllIcons.General.Delete,
                        actions.onDelete,
                    ),
                )
            }
        }
        // Batch actions sit below the destructive entries behind a separator,
        // for both empty and regular conversations.
        addSeparator()
        add(
            SimpleAction(
                MyMessageBundle.message("session.menu.batchActions"),
                menuIcon("session-batch"),
                actions.onMultiSelect,
            ),
        )
    }
    showActionPopup(group, onDismiss, host = host, anchor = anchor)
}

private fun showActionPopup(
    group: DefaultActionGroup,
    onDismiss: () -> Unit,
    host: JComponent? = null,
    anchor: Point? = null,
) {
    ApplicationManager.getApplication().invokeLater {
        val invoker = host ?: currentInvoker() ?: return@invokeLater
        val relative = anchor ?: run {
            val screenPoint = MouseInfo.getPointerInfo()?.location ?: return@invokeLater
            Point(screenPoint).also { SwingUtilities.convertPointFromScreen(it, invoker) }
        }
        val popup = ActionManager.getInstance().createActionPopupMenu(ActionPlaces.EDITOR_POPUP, group)
        applyMenuHandCursor(popup.component)
        var dismissed = false
        val fireDismiss = {
            if (!dismissed) {
                dismissed = true
                onDismiss()
            }
        }
        popup.component.addPopupMenuListener(object : PopupMenuListener {
            override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) = applyMenuHandCursor(popup.component)
            override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) = fireDismiss()
            override fun popupMenuCanceled(e: PopupMenuEvent) = fireDismiss()
        })
        popup.component.show(invoker, relative.x, relative.y)
    }
}

private fun applyMenuHandCursor(component: Component) {
    val hand = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    when (component) {
        is JMenu -> {
            component.cursor = hand
            component.menuComponents.forEach(::applyMenuHandCursor)
        }

        is JMenuItem -> component.cursor = hand

        is Container -> component.components.forEach(::applyMenuHandCursor)
    }
}

internal fun showNativeSessionGroupMenu(
    anchorHost: JComponent,
    anchor: Point,
    currentMode: SessionSortMode,
    onSelect: (SessionSortMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val select = { mode: SessionSortMode ->
        MenuSelectionManager.defaultManager().clearSelectedPath()
        ApplicationManager.getApplication().invokeLater { onSelect(mode) }
    }
    val sortGroup = DefaultActionGroup(MyMessageBundle.message("sessions.menu.sort"), true).apply {
        templatePresentation.icon = menuIcon("session-sort")
        add(
            SortModeAction(
                MyMessageBundle.message("sessions.sort.recent"),
                menuIcon("session-sort-recent"),
                currentMode == SessionSortMode.RECENT,
            ) { select(SessionSortMode.RECENT) },
        )
        add(
            SortModeAction(
                MyMessageBundle.message("sessions.sort.manual"),
                menuIcon("session-sort-manual"),
                currentMode == SessionSortMode.MANUAL,
            ) { select(SessionSortMode.MANUAL) },
        )
    }
    val group = DefaultActionGroup().apply {
        add(sortGroup)
    }
    showActionPopup(group, onDismiss, host = anchorHost, anchor = anchor)
}

private fun menuIcon(name: String): Icon {
    val variant = if (JBColor.isBright()) "light" else "dark"
    return IconLoader.getIcon("/icons/$name-$variant.svg", SessionSortMode::class.java)
}

internal fun showRenameDialog(
    project: Project,
    currentTitle: String?,
    hoverColor: java.awt.Color,
    onConfirm: (String) -> Unit,
) {
    ApplicationManager.getApplication().invokeLater {
        val dialog = object : DialogWrapper(project) {
            private val field = JTextField(currentTitle ?: "").apply {
                columns = 32
                selectionColor = hoverColor
                val lum = (0.299 * hoverColor.red + 0.587 * hoverColor.green + 0.114 * hoverColor.blue) / 255.0
                selectedTextColor = if (lum > 0.5) java.awt.Color.BLACK else java.awt.Color.WHITE
                addFocusListener(object : java.awt.event.FocusAdapter() {
                    override fun focusGained(e: java.awt.event.FocusEvent) = selectAll()
                })
            }
            init {
                title = MyMessageBundle.message("session.rename.title")
                setOKButtonText(MyMessageBundle.message("session.rename.ok"))
                setCancelButtonText(MyMessageBundle.message("session.rename.cancel"))
                init()
                field.selectAll()
                setOKActionEnabled(field.text.trim().isNotEmpty())
                field.document.addDocumentListener(object : javax.swing.event.DocumentListener {
                    override fun insertUpdate(e: javax.swing.event.DocumentEvent) = updateOkEnabled()
                    override fun removeUpdate(e: javax.swing.event.DocumentEvent) = updateOkEnabled()
                    override fun changedUpdate(e: javax.swing.event.DocumentEvent) = updateOkEnabled()
                    private fun updateOkEnabled() {
                        setOKActionEnabled(field.text.trim().isNotEmpty())
                    }
                })
            }
            override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = javax.swing.border.EmptyBorder(16, 16, 16, 16)
                add(field, BorderLayout.CENTER)
            }
            override fun getPreferredFocusedComponent(): JComponent = field
            override fun doOKAction() {
                val text = field.text.trim()
                if (text.isNotEmpty()) {
                    onConfirm(text)
                    close(OK_EXIT_CODE)
                }
            }
        }
        dialog.show()
    }
}

private fun currentInvoker(): java.awt.Component? {
    val focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
    if (focusOwner != null && focusOwner.isShowing) return focusOwner
    val windows = Window.getWindows()
    return windows.firstOrNull { it.isShowing }?.let { root ->
        SwingUtilities.getRootPane(root) ?: root
    }
}

private class SimpleAction(text: String, icon: Icon?, private val perform: () -> Unit) : AnAction(text, null, icon) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(e: AnActionEvent) = perform()
}

private class SortModeAction(
    text: String,
    icon: Icon?,
    private val selected: Boolean,
    private val perform: () -> Unit,
) : ToggleAction(text, null, icon) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun isSelected(e: AnActionEvent): Boolean = selected

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        if (state) perform()
    }
}
