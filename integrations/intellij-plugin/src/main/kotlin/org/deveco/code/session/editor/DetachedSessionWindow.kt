package org.deveco.code.session.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import javax.swing.JComponent
import javax.swing.JPanel

internal class DetachedSessionWindow(
    private val project: Project,
    hostEditor: SessionFileEditor,
    chatComponent: JComponent,
    background: Color,
) : Disposable {
    private val root = JPanel(BorderLayout()).apply {
        isOpaque = true
        this.background = background
    }
    private val sessionsPanel = devEcoComposePanel { DevEcoSessions(project, hostEditor = hostEditor) }
    private val sessionsHost = JPanel(BorderLayout()).apply {
        isOpaque = true
        this.background = background
        minimumSize = Dimension(JBUI.scale(240), 0)
        add(sessionsPanel, BorderLayout.CENTER)
    }
    private val sessionsVisible = mutableStateOf(true)
    private var expandedProportion = 0.26f
    private val splitter = OnePixelSplitter(false, expandedProportion).apply {
        setHonorComponentsMinimumSize(true)
        this.background = background
        firstComponent = sessionsHost
        secondComponent = chatComponent
    }
    private val header = devEcoComposePanel {
        DetachedSessionHeader(
            sessionsVisible = sessionsVisible.value,
            onSearch = { GlobalSearchDialog.open(project, root) },
            onToggleSessions = ::toggleSessions,
        )
    }.apply {
        // ComposePanel.getPreferredSize() measures its content with unbounded width,
        // which leaves a Row(fillMaxWidth) at ~32766px and pushes trailing actions
        // off-screen when BorderLayout.NORTH asks for the preferred height.
        preferredSize = Dimension(JBUI.scale(200), JBUI.scale(HEADER_HEIGHT_DP))
    }

    val component: JComponent = root

    init {
        root.add(header, BorderLayout.NORTH)
        root.add(splitter, BorderLayout.CENTER)
    }

    /**
     * Re-attaches the chat component to the splitter. During construction the
     * editor also adds the chat to its docked `presentationComponent`, which
     * reparents it away from this splitter; toggling to detached mode must put
     * it back or the chat area stays blank.
     */
    fun attachChat(component: JComponent) {
        splitter.secondComponent = null
        splitter.secondComponent = component
        splitter.revalidate()
        splitter.repaint()
    }

    fun updateBackground(color: Color) {
        root.background = color
        sessionsHost.background = color
        splitter.background = color
    }

    override fun dispose() {
        disposeComposePanel(sessionsPanel)
        disposeComposePanel(header)
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun disposeComposePanel(root: Component) {
        if (root is ComposePanel) root.dispose()
        if (root is Container) root.components.forEach(::disposeComposePanel)
    }

    private fun toggleSessions() {
        val show = !sessionsVisible.value
        if (!show) expandedProportion = splitter.proportion
        sessionsHost.isVisible = show
        if (show) splitter.proportion = expandedProportion
        sessionsVisible.value = show
        splitter.revalidate()
        splitter.repaint()
    }
}

@Composable
private fun DetachedSessionHeader(
    sessionsVisible: Boolean,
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
                key = DevEcoIcons.iconKey("panel-toggle-left"),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = color,
            )
        }
    }
}

private const val HEADER_HEIGHT_DP = 36
