package org.deveco.code.toolwindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.components.JBLabel
import com.intellij.util.concurrency.AppExecutorUtil
import org.deveco.code.MyMessageBundle
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.session.ui.composer.installComposerPasteDispatcher
import org.deveco.code.sessions.DevEcoSessions
import org.jetbrains.jewel.bridge.JewelComposePanel
import org.jetbrains.skia.ColorFilter
import java.awt.CardLayout
import java.awt.Dimension
import java.awt.LayoutManager
import java.util.concurrent.CompletableFuture
import javax.swing.JPanel
import javax.swing.SwingConstants

private const val MIN_WIDTH = 420
private const val LOADING_CARD = "loading"
private const val SESSIONS_CARD = "sessions"
private val log = Logger.getInstance(DevEcoToolWindowFactory::class.java)

private val skikoColorFilterPreload by lazy {
    CompletableFuture.runAsync(
        {
            val startedAt = System.currentTimeMillis()
            ColorFilter.luma
            log.info(
                "Initialized Skiko color filters off the EDT in ${System.currentTimeMillis() - startedAt} ms",
            )
        },
        AppExecutorUtil.getAppExecutorService(),
    )
}

internal fun ToolWindow.addDevEcoComposeTab(project: Project) {
    val cards = CardLayout()
    val wrapper = JPanel(cards)
    val contentHost = JPanel(object : LayoutManager {
        override fun addLayoutComponent(name: String?, comp: java.awt.Component?) = Unit
        override fun removeLayoutComponent(comp: java.awt.Component?) = Unit
        override fun preferredLayoutSize(parent: java.awt.Container) =
            Dimension(MIN_WIDTH, parent.components.firstOrNull()?.preferredSize?.height ?: 0)
        override fun minimumLayoutSize(parent: java.awt.Container) = Dimension(0, 0)
        override fun layoutContainer(parent: java.awt.Container) {
            if (parent.componentCount > 0) {
                // Let Compose re-layout while the divider is moving. Laying it
                // out wider than the host paints session titles under the split.
                parent.getComponent(0).setBounds(0, 0, parent.width, parent.height)
            }
        }
    }).apply {
        isOpaque = true
        minimumSize = Dimension(0, 0)
    }
    wrapper.add(
        JBLabel(
            MyMessageBundle.message("toolwindow.deveco.status.loading"),
            SwingConstants.CENTER,
        ),
        LOADING_CARD,
    )
    wrapper.add(contentHost, SESSIONS_CARD)
    cards.show(wrapper, LOADING_CARD)

    val content = com.intellij.ui.content.ContentFactory.getInstance().createContent(wrapper, "", false)
    contentManager.addContent(content)

    // AuthenticatedDevEcoSessions resolves this project service during composition.
    // Initialize it (and its lazy SessionOps) off the EDT so the first composition
    // does not block on service startup and plugin class loading.
    val servicePreload = CompletableFuture.runAsync(
        {
            DevEcoSessionActions.forProject(project).ops
            Unit
        },
        AppExecutorUtil.getAppExecutorService(),
    )

    CompletableFuture.allOf(
        ToolWindowPreloader.schedule(),
        ToolWindowPreloader.scheduleFontCacheWarmup(),
        servicePreload,
        skikoColorFilterPreload,
    ).whenComplete { _, failure ->
        if (failure != null) {
            log.warn("Tool window preload failed", failure)
        }
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || !content.isValid) return@invokeLater
            val wasActive = isActive
            val panel = JewelComposePanel { DevEcoSessions(project) }
            installComposerPasteDispatcher(panel)
            contentHost.add(panel)
            contentHost.revalidate()
            cards.show(wrapper, SESSIONS_CARD)
            // Keep the original focus restoration when the loading card loses focus.
            if (wasActive && isVisible && !isActive) activate(null)
        }
    }
}
