package org.deveco.code.search

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.impl.FileEditorManagerImpl
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.platform.devEcoComposePanel
import org.deveco.code.session.SESSION_REFRESH_TOPIC
import org.deveco.code.session.SessionStorage
import org.deveco.code.util.openProductSettings
import org.deveco.code.util.runInEdt
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagLayout
import java.awt.LayoutManager
import java.awt.Point
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import java.util.Collections
import java.util.WeakHashMap
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

private const val WINDOW_ARC = 24f
private val log = Logger.getInstance("GlobalSearchDialog")

internal class GlobalSearchDialog private constructor(private val hostProject: Project) {
    private lateinit var popup: JBPopup

    private fun show() {
        val frame = WindowManager.getInstance().getFrame(hostProject)
            ?.takeIf { it.isShowing && it.width > 0 && it.height > 0 }
            ?: return
        val service = hostProject.getService(AcpClientService::class.java)
        val content = devEcoComposePanel {
            GlobalSearchScreen(
                project = hostProject,
                service = service,
                onClose = ::close,
                onOpenSession = { id, title, archived ->
                    close()
                    hostProject.runInEdt { openSession(id, title, archived) }
                },
                onOpenArtifact = { file ->
                    close()
                    openArtifact(file)
                },
                onOpenSettings = { id, filter ->
                    close()
                    hostProject.openProductSettings(id, filter)
                },
            )
        }.apply {
            isOpaque = false
            background = Color(0, 0, 0, 0)
        }
        content.preferredSize = Dimension(DEFAULT_WIDTH, DEFAULT_HEIGHT)
        val card = SearchDialogSurfacePanel(BorderLayout()).apply {
            add(createHeader(), BorderLayout.NORTH)
            add(content, BorderLayout.CENTER)
            preferredSize = Dimension(DEFAULT_WIDTH, DEFAULT_HEIGHT + HEADER_HEIGHT)
            minimumSize = Dimension(520, 400)
        }
        val container = JPanel(BorderLayout()).apply {
            isOpaque = false
            background = Color(0, 0, 0, 0)
            preferredSize = Dimension(DEFAULT_WIDTH, DEFAULT_HEIGHT + HEADER_HEIGHT)
            add(card)
        }
        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(container, content)
            .setRequestFocus(true)
            .setFocusable(true)
            .setResizable(false)
            .setMovable(false)
            .setShowBorder(false)
            .setShowShadow(false)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
            .setCancelOnWindowDeactivation(true)
            .setNormalWindowLevel(true)
            .setCancelKeyEnabled(false)
            .setFocusOwners(arrayOf(frame.rootPane))
            .setCancelCallback {
                removeFromOpenDialogs()
                true
            }
            .createPopup()
        synchronized(openDialogs) {
            openDialogs[hostProject] = this
        }
        val size = Dimension(DEFAULT_WIDTH, DEFAULT_HEIGHT + HEADER_HEIGHT)
        popup.setSize(size)
        val host = frame.rootPane
        popup.show(
            RelativePoint(
                host,
                Point(
                    ((host.width - size.width) / 2).coerceAtLeast(0),
                    ((host.height - size.height) / 2).coerceAtLeast(0),
                ),
            ),
        )
        content.requestFocusInWindow()
    }

    private fun createHeader(): JComponent {
        val titleLabel = JBLabel(MyMessageBundle.message("search.global.title")).apply {
            foreground = JBColor(0x1E1F22, 0xDFE1E5)
            font = UIUtil.getLabelFont().deriveFont(Font.BOLD, 15f)
        }
        val closeButton = JButton(AllIcons.Actions.Close).apply {
            toolTipText = MyMessageBundle.message("search.global.close")
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isFocusable = false
            isFocusPainted = false
            isContentAreaFilled = false
            isBorderPainted = false
            isOpaque = false
            isRolloverEnabled = true
            border = JBUI.Borders.empty(4)
            preferredSize = Dimension(28, 28)
            addActionListener { close() }
        }
        val closeButtonHolder = JPanel(GridBagLayout()).apply {
            isOpaque = false
            preferredSize = Dimension(28, HEADER_HEIGHT)
            add(closeButton)
        }
        return JPanel(BorderLayout()).apply {
            background = DevEcoTheme.searchHeaderSurface
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLine(DevEcoTheme.searchHeaderBorder, 0, 0, 1, 0),
                JBUI.Borders.empty(0, 16, 0, 12),
            )
            preferredSize = Dimension(0, HEADER_HEIGHT)
            add(titleLabel, BorderLayout.WEST)
            add(closeButtonHolder, BorderLayout.EAST)
        }
    }

    private fun close() {
        if (::popup.isInitialized) popup.cancel()
    }

    private fun isShowing(): Boolean = ::popup.isInitialized && popup.content.isShowing

    private fun focusContent() {
        if (::popup.isInitialized) popup.content.requestFocusInWindow()
    }

    private fun removeFromOpenDialogs() {
        synchronized(openDialogs) {
            if (openDialogs[hostProject] === this) openDialogs.remove(hostProject)
        }
    }

    private fun openSession(id: String, title: String, archived: Boolean) {
        if (!archived) {
            DevEcoSessionActions.forProject(hostProject).ops.openSession(id, title)
            return
        }
        val confirmed = Messages.showOkCancelDialog(
            hostProject,
            MyMessageBundle.message("search.global.archived.restore.confirm"),
            MyMessageBundle.message("search.global.title"),
            MyMessageBundle.message("search.global.archived.restore.action"),
            MyMessageBundle.message("search.global.archived.restore.cancel"),
            Messages.getQuestionIcon(),
        ) == Messages.OK
        if (!confirmed) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                hostProject.getService(AcpClientService::class.java).unarchiveSession(id)
                SessionStorage.unarchive(hostProject, id)
            } catch (e: Exception) {
                log.warn("Failed to restore archived session $id before opening", e)
                hostProject.runInEdt {
                    Messages.showErrorDialog(
                        hostProject,
                        MyMessageBundle.message("search.global.archived.restore.failed"),
                        MyMessageBundle.message("search.global.title"),
                    )
                }
                return@executeOnPooledThread
            }
            hostProject.runInEdt {
                hostProject.messageBus.syncPublisher(SESSION_REFRESH_TOPIC).onSessionsChanged()
                DevEcoSessionActions.forProject(hostProject).ops.openSession(id, title)
            }
        }
    }

    private fun openArtifact(path: String) {
        val normalized = path.replace('\\', '/')
        val file = LocalFileSystem.getInstance().refreshAndFindFileByPath(normalized)
        if (file == null) {
            Messages.showErrorDialog(
                hostProject,
                MyMessageBundle.message("search.global.artifact.missing", normalized),
                MyMessageBundle.message("search.global.title"),
            )
            return
        }
        val manager = FileEditorManager.getInstance(hostProject) as? FileEditorManagerImpl
        if (manager != null) {
            manager.openFile(file, true)
        } else {
            FileEditorManager.getInstance(hostProject).openFile(file, true)
        }
    }

    companion object {
        private const val DEFAULT_WIDTH = 680
        private const val DEFAULT_HEIGHT = 520
        private const val HEADER_HEIGHT = 42
        private val openDialogs = Collections.synchronizedMap(WeakHashMap<Project, GlobalSearchDialog>())

        fun open(project: Project) {
            ApplicationManager.getApplication().invokeLater {
                val existing = synchronized(openDialogs) { openDialogs[project] }
                if (existing != null && existing.isShowing()) {
                    existing.focusContent()
                    return@invokeLater
                }
                synchronized(openDialogs) {
                    if (openDialogs[project] === existing) openDialogs.remove(project)
                }
                GlobalSearchDialog(project).show()
            }
        }
    }
}

private class SearchDialogSurfacePanel(layout: LayoutManager) : JPanel(layout) {
    init {
        isOpaque = false
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val g = graphics.create() as Graphics2D
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = DevEcoTheme.searchDialogSurface
        g.fillRoundRect(0, 0, width, height, WINDOW_ARC.toInt(), WINDOW_ARC.toInt())
        g.dispose()
    }

    override fun paintChildren(graphics: Graphics) {
        val g = graphics.create() as Graphics2D
        g.clip(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), WINDOW_ARC, WINDOW_ARC))
        super.paintChildren(g)
        g.dispose()
    }

    override fun paint(graphics: Graphics) {
        super.paint(graphics)
        val g = graphics.create() as Graphics2D
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = DevEcoTheme.searchDialogBorder
        g.draw(
            RoundRectangle2D.Float(
                0.5f,
                0.5f,
                width - 1f,
                height - 1f,
                WINDOW_ARC - 1f,
                WINDOW_ARC - 1f,
            ),
        )
        g.dispose()
    }
}
