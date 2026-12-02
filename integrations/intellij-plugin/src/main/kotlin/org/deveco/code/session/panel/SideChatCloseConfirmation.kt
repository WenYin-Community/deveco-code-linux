package org.deveco.code.session.panel

import com.intellij.CommonBundle
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.ui.JBUI
import org.deveco.code.MyMessageBundle
import java.awt.BorderLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.JComponent
import javax.swing.JPanel

private val DONT_ASK_KEY = com.intellij.openapi.util.Key.create<Boolean>("deveco.panel.sidechat.close.dontAsk")

/**
 * Closing a side-chat tab deletes the branch (v7, Codex parity): a confirmed
 * close cancels the turn and removes the session, so it asks first.
 * "Don't ask again" is remembered per project for the IDE's lifetime.
 */
internal object SideChatCloseConfirmation {
    fun dontAsk(project: Project): Boolean = project.getUserData(DONT_ASK_KEY) == true

    fun rememberDontAsk(project: Project) {
        project.putUserData(DONT_ASK_KEY, true)
    }

    /**
     * Returns true when the tab may be closed. [deleteOnConfirm] runs on a
     * pooled thread after the user confirmed (it hits the HTTP sidecar).
     */
    fun confirm(project: Project, sessionId: String?, delete: (String) -> Unit): Boolean {
        if (dontAsk(project)) {
            sessionId?.let { scheduleDelete(it, delete) }
            return true
        }
        val dialog = Dialog(project)
        val confirmed = dialog.showAndGet()
        if (!confirmed) return false
        if (dialog.dontAskAgain) rememberDontAsk(project)
        sessionId?.let { scheduleDelete(it, delete) }
        return true
    }

    private fun scheduleDelete(sessionId: String, delete: (String) -> Unit) {
        com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { delete(sessionId) }
                .onFailure {
                    com.intellij.openapi.diagnostic.Logger.getInstance(SideChatCloseConfirmation::class.java)
                        .warn("panel: side chat deletion failed for $sessionId", it)
                }
        }
    }

    private class Dialog(project: Project) : DialogWrapper(project) {
        var dontAskAgain = false
            private set

        private val checkbox = JBCheckBox(MyMessageBundle.message("panel.sidechat.close.dont.ask"))

        init {
            title = MyMessageBundle.message("panel.sidechat.close.title")
            setCancelButtonText(CommonBundle.getCancelButtonText())
            setOKButtonText(MyMessageBundle.message("panel.sidechat.close.confirm"))
            init()
        }

        override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(10))).apply {
            border = JBUI.Borders.empty(4, 8)
            add(
                com.intellij.ui.components.JBLabel(MyMessageBundle.message("panel.sidechat.close.text")),
                BorderLayout.CENTER,
            )
            add(
                JPanel(GridBagLayout()).apply {
                    add(
                        checkbox,
                        GridBagConstraints(
                            0,
                            0,
                            1,
                            1,
                            0.0,
                            0.0,
                            GridBagConstraints.WEST,
                            GridBagConstraints.NONE,
                            Insets(0, 0, 0, 0),
                            0,
                            0,
                        ),
                    )
                },
                BorderLayout.SOUTH,
            )
        }

        override fun doOKAction() {
            dontAskAgain = checkbox.isSelected
            super.doOKAction()
        }
    }
}
