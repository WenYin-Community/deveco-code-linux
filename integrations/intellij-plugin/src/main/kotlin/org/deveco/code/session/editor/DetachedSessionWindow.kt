package org.deveco.code.session.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.OnePixelSplitter
import com.intellij.util.ui.JBUI
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.platform.devEcoComposePanel
import org.deveco.code.search.GlobalSearchDialog
import org.deveco.code.session.ui.messages.ActionButton
import org.deveco.code.sessions.DevEcoSessions
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

internal class DetachedSessionWindow(
    private val project: Project,
    hostEditor: SessionFileEditor,
    chatComponent: JComponent,
    backgroundColor: Color,
) : Disposable {
    private val root = JPanel(BorderLayout()).apply {
        isOpaque = true
        background = backgroundColor
    }
    private val sessionsPanel = devEcoComposePanel { DevEcoSessions(project, hostEditor = hostEditor) }
    private val sessionsVisible = mutableStateOf(true)
    private val sessionsOnLeft = mutableStateOf(false)
    private var sessionsProportion = 0.26f
    private var pendingSessionsWidth: Int? = null
    private val header = devEcoComposePanel {
        DetachedSessionHeader(
            sessionsVisible = sessionsVisible.value,
            sessionsOnLeft = sessionsOnLeft.value,
            onSearch = { GlobalSearchDialog.open(project, root) },
            onToggleSessions = ::toggleSessions,
        )
    }.apply {
        // ComposePanel.getPreferredSize() measures its content with unbounded width,
        // which leaves a Row(fillMaxWidth) at ~32766px and pushes trailing actions
        // off-screen when BorderLayout.NORTH asks for the preferred height.
        preferredSize = Dimension(JBUI.scale(200), JBUI.scale(HEADER_HEIGHT_DP))
    }
    private val sessionsHost = JPanel(BorderLayout()).apply {
        isOpaque = true
        background = backgroundColor
        minimumSize = Dimension(JBUI.scale(240), 0)
        add(header, BorderLayout.NORTH)
        add(sessionsPanel, BorderLayout.CENTER)
    }
    private val collapsedRail = devEcoComposePanel {
        DetachedSessionsRail(
            sessionsOnLeft = sessionsOnLeft.value,
            onToggleSessions = ::toggleSessions,
        )
    }.apply {
        isOpaque = true
        background = backgroundColor
        preferredSize = Dimension(JBUI.scale(RAIL_WIDTH_DP), JBUI.scale(200))
        isVisible = false
    }
    private val splitter = OnePixelSplitter(false, 1f - sessionsProportion).apply {
        setHonorComponentsMinimumSize(true)
        background = backgroundColor
    }
    private val layoutListener = object : ComponentAdapter() {
        override fun componentResized(e: ComponentEvent) {
            applyPendingSessionsWidth()
        }
    }
    private val showListener = HierarchyListener { event ->
        if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && root.isShowing) {
            SwingUtilities.invokeLater(::applyPendingSessionsWidth)
        }
    }

    val component: JComponent = root

    init {
        root.add(splitter, BorderLayout.CENTER)
        root.add(collapsedRail, BorderLayout.EAST)
        root.addComponentListener(layoutListener)
        root.addHierarchyListener(showListener)
    }

    /**
     * Re-attaches the chat component to the splitter. During construction the
     * editor also adds the chat to its docked `presentationComponent`, which
     * reparents it away from this splitter; toggling to detached mode must put
     * it back or the chat area stays blank.
     */
    fun attachChat(component: JComponent, layout: DetachedSessionLayout) {
        val onLeft = layout.anchor == ToolWindowAnchor.LEFT
        sessionsOnLeft.value = onLeft
        pendingSessionsWidth = layout.sessionsWidth.takeIf { it > 0 }
        splitter.firstComponent = null
        splitter.secondComponent = null
        splitter.firstComponent = if (onLeft) sessionsHost else component
        splitter.secondComponent = if (onLeft) component else sessionsHost
        sessionsHost.isVisible = sessionsVisible.value
        collapsedRail.isVisible = !sessionsVisible.value
        root.remove(collapsedRail)
        root.add(collapsedRail, if (onLeft) BorderLayout.WEST else BorderLayout.EAST)
        if (sessionsVisible.value) applySessionsProportion()
        applyPendingSessionsWidth()
        splitter.revalidate()
        splitter.repaint()
        root.revalidate()
        root.repaint()
    }

    fun updateBackground(color: Color) {
        root.background = color
        sessionsHost.background = color
        splitter.background = color
        collapsedRail.background = color
    }

    override fun dispose() {
        root.removeComponentListener(layoutListener)
        root.removeHierarchyListener(showListener)
        disposeComposePanel(sessionsPanel)
        disposeComposePanel(header)
        disposeComposePanel(collapsedRail)
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun disposeComposePanel(root: Component) {
        if (root is ComposePanel) root.dispose()
        if (root is Container) root.components.forEach(::disposeComposePanel)
    }

    private fun toggleSessions() {
        val show = !sessionsVisible.value
        if (!show) {
            sessionsProportion = if (sessionsOnLeft.value) splitter.proportion else 1f - splitter.proportion
        }
        sessionsHost.isVisible = show
        collapsedRail.isVisible = !show
        if (show) applySessionsProportion()
        sessionsVisible.value = show
        root.revalidate()
        root.repaint()
        splitter.revalidate()
        splitter.repaint()
    }

    private fun applySessionsProportion() {
        splitter.proportion = if (sessionsOnLeft.value) sessionsProportion else 1f - sessionsProportion
    }

    private fun applyPendingSessionsWidth() {
        val width = pendingSessionsWidth ?: return
        if (!root.isShowing || root.width <= 0) return
        pendingSessionsWidth = null
        sessionsProportion = (width.toFloat() / root.width).coerceIn(0.08f, 0.7f)
        if (sessionsVisible.value) applySessionsProportion()
        splitter.revalidate()
        splitter.repaint()
    }
}

@Composable
private fun DetachedSessionHeader(
    sessionsVisible: Boolean,
    sessionsOnLeft: Boolean,
    onSearch: () -> Unit,
    onToggleSessions: () -> Unit,
) {
    val searchLabel = MyMessageBundle.message("search.global.action")
    val toggleLabel = MyMessageBundle.message(
        if (sessionsVisible) {
            "toolwindow.deveco.sessions.hide"
        } else {
            "toolwindow.deveco.sessions.show"
        },
    )
    Row(
        Modifier
            .fillMaxWidth()
            .height(HEADER_HEIGHT_DP.dp)
            .background(DevEcoTheme.panel)
            .padding(start = 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = MyMessageBundle.message("toolwindow.stripe.DevEco Code"),
            color = DevEcoTheme.foreground,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.weight(1f))
        ActionButton(
            onClick = onSearch,
            tint = DevEcoTheme.controlIcon,
            hoverTint = DevEcoTheme.linkAccent,
            tooltipText = searchLabel,
        ) { color ->
            Icon(
                key = DevEcoIcons.iconKey("search"),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = color,
            )
        }
        ActionButton(
            onClick = onToggleSessions,
            tint = DevEcoTheme.controlIcon,
            hoverTint = DevEcoTheme.linkAccent,
            tooltipText = toggleLabel,
        ) { color ->
            Icon(
                key = DevEcoIcons.iconKey(toggleIcon(sessionsOnLeft)),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = color,
            )
        }
    }
}

@Composable
private fun DetachedSessionsRail(
    sessionsOnLeft: Boolean,
    onToggleSessions: () -> Unit,
) {
    val toggleLabel = MyMessageBundle.message("toolwindow.deveco.sessions.show")
    Column(
        Modifier
            .fillMaxSize()
            .background(DevEcoTheme.panel)
            .padding(top = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ActionButton(
            onClick = onToggleSessions,
            tint = DevEcoTheme.controlIcon,
            hoverTint = DevEcoTheme.linkAccent,
            tooltipText = toggleLabel,
        ) { color ->
            Icon(
                key = DevEcoIcons.iconKey(toggleIcon(sessionsOnLeft)),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = color,
            )
        }
    }
}

internal data class DetachedSessionLayout(
    val anchor: ToolWindowAnchor,
    val sessionsWidth: Int,
)

internal fun detachedSessionLayout(project: Project): DetachedSessionLayout {
    val toolWindow = ToolWindowManager.getInstance(project)
        .getToolWindow(SessionEditorRegistry.TOOL_WINDOW_ID)
    return DetachedSessionLayout(
        anchor = toolWindow?.anchor ?: ToolWindowAnchor.LEFT,
        sessionsWidth = toolWindow?.component?.width?.takeIf { it > 0 } ?: 0,
    )
}

private fun toggleIcon(sessionsOnLeft: Boolean): String =
    if (sessionsOnLeft) "panel-toggle-left" else "panel-toggle"

private const val HEADER_HEIGHT_DP = 36
private const val RAIL_WIDTH_DP = 36
