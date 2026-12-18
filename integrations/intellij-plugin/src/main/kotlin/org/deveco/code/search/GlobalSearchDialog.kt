package org.deveco.code.search

import androidx.compose.runtime.mutableStateOf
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
import com.intellij.ui.components.JBTextField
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
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.LayoutManager
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.geom.RoundRectangle2D
import java.util.Collections
import java.util.WeakHashMap
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

private const val WINDOW_ARC = 24f
private val log = Logger.getInstance("GlobalSearchDialog")

internal class GlobalSearchDialog private constructor(private val hostProject: Project) {
    private lateinit var popup: JBPopup
    private lateinit var searchField: JBTextField

    private fun show(host: JComponent) {
        val service = hostProject.getService(AcpClientService::class.java)
        val query = mutableStateOf("")
        val actions = GlobalSearchActions()
        val field = JBTextField().apply {
            isOpaque = false
            border = JBUI.Borders.empty()
            font = UIUtil.getLabelFont().deriveFont(17f)
            foreground = JBColor.namedColor("Label.foreground", 0xDFE1E5)
            caretColor = JBColor.namedColor("Component.accentColor", 0x3574F0)
            margin = Insets(0, 0, 0, 0)
            emptyText.setText(MyMessageBundle.message("search.global.placeholder"))
            emptyText.setFont(getFont())
        }
        searchField = field
        val clearButton = JButton(AllIcons.Actions.Close).apply {
            toolTipText = MyMessageBundle.message("search.global.clear")
            isFocusable = false
            isFocusPainted = false
            isContentAreaFilled = false
            isBorderPainted = false
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            border = JBUI.Borders.empty(4)
            preferredSize = Dimension(24, 24)
            isVisible = false
            addActionListener {
                field.text = ""
                query.value = ""
                field.requestFocusInWindow()
            }
        }
        field.document.addDocumentListener(
            object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) = update()
                override fun removeUpdate(e: DocumentEvent) = update()
                override fun changedUpdate(e: DocumentEvent) = update()

                private fun update() {
                    query.value = field.text
                    clearButton.isVisible = field.text.isNotEmpty()
                    clearButton.parent?.revalidate()
                }
            },
        )
        installSearchFieldKeys(field, actions)
        val searchRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 18, 0, 18)
            preferredSize = Dimension(0, 54)
            add(field, BorderLayout.CENTER)
            add(
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(0, 10, 0, 0)
                    add(clearButton, BorderLayout.CENTER)
                },
                BorderLayout.EAST,
            )
        }
        val setQuery: (String) -> Unit = { value ->
            if (query.value != value) query.value = value
            if (field.text != value) field.text = value
        }
        val content = devEcoComposePanel {
            GlobalSearchScreen(
                project = hostProject,
                service = service,
                query = query.value,
                onQueryChange = setQuery,
                actions = actions,
                onRequestSearchFocus = { field.requestFocusInWindow() },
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
            add(
                JPanel().apply {
                    layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                    isOpaque = false
                    add(createHeader())
                    add(searchRow)
                },
                BorderLayout.NORTH,
            )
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
            .createComponentPopupBuilder(container, field)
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
            .setFocusOwners(arrayOf(host))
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
        popup.show(
            RelativePoint(
                host,
                Point(
                    ((host.width - size.width) / 2).coerceAtLeast(0),
                    ((host.height - size.height) / 2).coerceAtLeast(0),
                ),
            ),
        )
        field.requestFocusInWindow()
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
        if (::searchField.isInitialized) searchField.requestFocusInWindow()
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

        fun open(project: Project, anchor: Component? = null) {
            ApplicationManager.getApplication().invokeLater {
                val existing = synchronized(openDialogs) { openDialogs[project] }
                if (existing != null && existing.isShowing()) {
                    existing.focusContent()
                    return@invokeLater
                }
                synchronized(openDialogs) {
                    if (openDialogs[project] === existing) openDialogs.remove(project)
                }
                val host = anchor?.let { SwingUtilities.getRootPane(it) }
                    ?.takeIf { it.isShowing && it.width > 0 && it.height > 0 }
                    ?: WindowManager.getInstance().getFrame(project)?.rootPane
                        ?.takeIf { it.isShowing && it.width > 0 && it.height > 0 }
                    ?: return@invokeLater
                GlobalSearchDialog(project).show(host)
            }
        }
    }
}

private fun installSearchFieldKeys(field: JBTextField, actions: GlobalSearchActions) {
    fun bind(stroke: KeyStroke, id: String, action: () -> Unit) {
        field.inputMap.put(stroke, id)
        field.actionMap.put(
            id,
            object : AbstractAction() {
                override fun actionPerformed(event: ActionEvent) = action()
            },
        )
    }

    bind(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "deveco.search.close") { actions.close() }
    bind(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0), "deveco.search.previousTab") { actions.switchTab(true) }
    bind(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0), "deveco.search.nextTab") { actions.switchTab(false) }
    bind(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), "deveco.search.down") { actions.moveSelection(1) }
    bind(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0), "deveco.search.up") { actions.moveSelection(-1) }
    bind(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "deveco.search.activate") { actions.activateSelected() }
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
