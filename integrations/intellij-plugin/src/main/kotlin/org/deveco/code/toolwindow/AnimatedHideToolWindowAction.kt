package org.deveco.code.toolwindow

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.ActionToolbarImpl
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.ThreeComponentsSplitter
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.openapi.wm.ex.ToolWindowManagerListener.ToolWindowManagerEventType
import com.intellij.openapi.wm.impl.ToolWindowImpl
import com.intellij.toolWindow.ToolWindowHeader
import com.intellij.toolWindow.ToolWindowPane
import com.intellij.ui.JBColor
import com.intellij.ui.UIBundle
import javax.swing.Timer
import kotlin.math.roundToInt

private const val ANIMATION_FRAME_MS = 16
private const val ANIMATION_DURATION_MS = 220
private const val COMMON_ACTIONS_FIELD = "\$commonActionsGroup"
private const val NATIVE_HIDE_ACTION_CLASS = "com.intellij.toolWindow.ToolWindowHeader\$HideAction"
private const val NATIVE_OPTIONS_ACTION_CLASS = "com.intellij.toolWindow.ToolWindowHeader\$ShowOptionsAction"
private const val HORIZONTAL_SPLITTER_FIELD = "horizontalSplitter"
private const val VERTICAL_SPLITTER_FIELD = "verticalSplitter"
private const val ANIMATION_CLIENT_PROPERTY = "deveco.toolWindow.visibilityAnimation"

private val log = Logger.getInstance(AnimatedHideToolWindowAction::class.java)

internal fun ToolWindow.installAnimatedHideAction() {
    val window = this as? ToolWindowImpl ?: return
    val animation = window.visibilityAnimation()
    val header = window.decorator.header
    val toolbar = toolbar(header) ?: return
    val commonActions = commonActionsGroup(toolbar.actionGroup) ?: run {
        log.warn("Unable to locate tool window common actions")
        return
    }
    commonActions.getChildActionsOrStubs()
        .filter {
            it.javaClass.name == NATIVE_HIDE_ACTION_CLASS ||
                it.javaClass.name == NATIVE_OPTIONS_ACTION_CLASS ||
                it is AnimatedHideToolWindowAction
        }
        .forEach { commonActions.remove(it) }
    commonActions.add(AnimatedHideToolWindowAction(window, animation))
    toolbar.updateActionsAsync()
}

/**
 * Moving the window to another anchor re-shows it without transferring focus, so an
 * active window silently loses its selected stripe highlight. Re-activate after the
 * move only when the window was active during this visibility stint, so windows the
 * user merely parked open never steal focus.
 */
internal fun ToolWindow.installAnchorMoveActivationRestore() {
    val window = this as? ToolWindowImpl ?: return
    var activeSinceShow = false
    window.project.messageBus.connect(window.disposable).subscribe(
        ToolWindowManagerListener.TOPIC,
        object : ToolWindowManagerListener {
            override fun stateChanged(
                manager: ToolWindowManager,
                toolWindow: ToolWindow,
                eventType: ToolWindowManagerEventType,
            ) {
                if (toolWindow !== window) return
                when (eventType) {
                    ToolWindowManagerEventType.ActivateToolWindow -> activeSinceShow = true

                    ToolWindowManagerEventType.HideToolWindow -> activeSinceShow = false

                    ToolWindowManagerEventType.SetToolWindowAnchor,
                    ToolWindowManagerEventType.SetSideToolAndAnchor,
                    -> if (activeSinceShow && window.isVisible && !window.isActive) {
                        ApplicationManager.getApplication().invokeLater {
                            if (!window.project.isDisposed && window.isVisible && !window.isActive) {
                                window.activate(null)
                            }
                        }
                    }

                    else -> Unit
                }
            }
        },
    )
}

private fun ToolWindowImpl.visibilityAnimation(): AnimatedToolWindowVisibility {
    val existing = component.getClientProperty(ANIMATION_CLIENT_PROPERTY) as? AnimatedToolWindowVisibility
    if (existing != null) return existing
    return AnimatedToolWindowVisibility(this).also { animation ->
        component.putClientProperty(ANIMATION_CLIENT_PROPERTY, animation)
        project.messageBus.connect(disposable).subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun stateChanged(
                    manager: ToolWindowManager,
                    toolWindow: ToolWindow,
                    eventType: ToolWindowManagerEventType,
                ) {
                    if (toolWindow !== this@visibilityAnimation) return
                    when (eventType) {
                        ToolWindowManagerEventType.HideToolWindow -> animation.markHidden()

                        ToolWindowManagerEventType.ActivateToolWindow,
                        ToolWindowManagerEventType.ShowToolWindow,
                        -> animation.animateShow()

                        else -> Unit
                    }
                }
            },
        )
    }
}

private fun toolbar(header: ToolWindowHeader): ActionToolbarImpl? = runCatching {
    ToolWindowHeader::class.java.getDeclaredField("toolbar").apply { isAccessible = true }
        .get(header) as? ActionToolbarImpl
}.getOrNull()

private fun commonActionsGroup(group: ActionGroup): DefaultActionGroup? = runCatching {
    group.javaClass.getDeclaredField(COMMON_ACTIONS_FIELD).apply { isAccessible = true }
        .get(group) as? DefaultActionGroup
}.getOrNull()

private class AnimatedHideToolWindowAction(
    private val toolWindow: ToolWindowImpl,
    private val animation: AnimatedToolWindowVisibility,
) : DumbAwareAction() {

    init {
        templatePresentation.icon = collapseIcon(toolWindow.anchor)
        templatePresentation.text = UIBundle.message("tool.window.hide.action.name")
        ActionManager.getInstance().getAction("HideActiveWindow")?.let {
            templatePresentation.description = it.templatePresentation.description
        }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        event.presentation.icon = collapseIcon(toolWindow.anchor)
        event.presentation.text = templatePresentation.text
        event.presentation.description = templatePresentation.description
        event.presentation.isEnabledAndVisible = toolWindow.isVisible && !toolWindow.project.isDisposed
    }

    override fun actionPerformed(event: AnActionEvent) {
        animation.animateHide()
    }
}

private class AnimatedToolWindowVisibility(private val toolWindow: ToolWindowImpl) {
    private enum class Mode {
        SHOW,
        HIDE,
    }

    private var timer: Timer? = null
    private var mode: Mode? = null
    private var splitter: ThreeComponentsSplitter? = null
    private var originalMinSize = 0
    private var splitterPrepared = false
    private var wasHidden = !toolWindow.isVisible

    fun markHidden() {
        wasHidden = true
    }

    fun animateHide() {
        if (toolWindow.project.isDisposed) return
        stopTimer()
        val start = toolWindow.extent()
        if (start <= 0) {
            toolWindow.hide(null)
            wasHidden = true
            return
        }
        prepareSplitter()
        animate(
            animationMode = Mode.HIDE,
            from = start,
            to = 0,
            restoreExtentOnFinish = start,
        ) {
            toolWindow.hide(null)
            wasHidden = true
        }
    }

    fun animateShow() {
        if (!wasHidden || !toolWindow.isVisible || toolWindow.project.isDisposed) return
        if (mode == Mode.SHOW) return
        stopTimer()
        val target = toolWindow.extent()
        if (target <= 0) return
        wasHidden = false
        prepareSplitter()
        toolWindow.stretchBy(-target)
        animate(
            animationMode = Mode.SHOW,
            from = 0,
            to = target,
            restoreExtentOnFinish = null,
        ) {}
    }

    private fun animate(animationMode: Mode, from: Int, to: Int, restoreExtentOnFinish: Int?, after: () -> Unit) {
        mode = animationMode
        val startedAt = System.nanoTime()
        val animation = Timer(ANIMATION_FRAME_MS, null)
        animation.addActionListener {
            if (!toolWindow.isVisible || toolWindow.project.isDisposed) {
                animation.stop()
                finishAnimation()
                return@addActionListener
            }
            val progress = (((System.nanoTime() - startedAt) / 1_000_000f) / ANIMATION_DURATION_MS.toFloat())
                .coerceIn(0f, 1f)
            val remaining = 1f - progress
            val eased = 1f - remaining * remaining * remaining
            val extent = (from + (to - from) * eased).roundToInt()
            toolWindow.stretchBy(extent - toolWindow.extent())
            if (progress < 1f) return@addActionListener
            animation.stop()
            if (restoreExtentOnFinish != null) {
                toolWindow.stretchBy(restoreExtentOnFinish - toolWindow.extent())
            }
            finishAnimation()
            after()
        }
        timer = animation
        animation.start()
    }

    private fun stopTimer() {
        timer?.stop()
        timer = null
    }

    private fun prepareSplitter() {
        if (splitterPrepared) return
        splitterPrepared = true
        splitter = toolWindow.collapseSplitter()
        originalMinSize = splitter?.minSize ?: 0
        splitter?.minSize = 0
    }

    private fun finishAnimation() {
        timer = null
        mode = null
        splitter?.minSize = originalMinSize
        splitter = null
        splitterPrepared = false
    }
}

private fun collapseIcon(anchor: ToolWindowAnchor) = run {
    val variant = if (JBColor.isBright()) "light" else "dark"
    val side = if (anchor == ToolWindowAnchor.LEFT) "left-" else ""
    IconLoader.getIcon("/icons/panel-toggle-$side$variant.svg", AnimatedHideToolWindowAction::class.java)
}

private val ToolWindowImpl.isHorizontal: Boolean
    get() = anchor == ToolWindowAnchor.LEFT || anchor == ToolWindowAnchor.RIGHT

private fun ToolWindowImpl.extent(): Int {
    val size = toolWindowManager.getToolWindowPane(this).getComponentSize(this) ?: component.size
    return if (isHorizontal) size.width else size.height
}

private fun ToolWindowImpl.stretchBy(delta: Int) {
    if (isHorizontal) stretchWidth(delta) else stretchHeight(delta)
}

private fun ToolWindowImpl.collapseSplitter(): ThreeComponentsSplitter? = runCatching {
    val field = if (anchor == ToolWindowAnchor.LEFT || anchor == ToolWindowAnchor.RIGHT) {
        HORIZONTAL_SPLITTER_FIELD
    } else {
        VERTICAL_SPLITTER_FIELD
    }
    ToolWindowPane::class.java.getDeclaredField(field).apply { isAccessible = true }
        .get(toolWindowManager.getToolWindowPane(this)) as? ThreeComponentsSplitter
}.getOrNull()
