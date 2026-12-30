package org.deveco.code.platform

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import com.intellij.util.ui.UIUtil
import org.deveco.code.session.ui.composer.ComposerPopupOverlayHost
import org.deveco.code.session.ui.composer.ComposerPopupOverlayState
import org.deveco.code.session.ui.composer.LocalComposerPopupOverlay
import org.deveco.code.session.ui.composer.composerPopupOutsidePressModifier
import org.deveco.code.session.ui.composer.installComposerPasteDispatcher
import org.jetbrains.jewel.bridge.JewelComposePanel
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Graphics
import javax.swing.JComponent
import javax.swing.JPanel

internal val LocalComposePanel = staticCompositionLocalOf<ComposePanel?> { null }

// Compose keeps SwingPanel interop groups internal. When interop is placed
// below Compose's invisible/content layers, removing groups while the Skia
// content paints shrinks the child list during JComponent.paintChildren()'s
// backward traversal and can invalidate its next getComponent(index) call.
// Placing interop above Skia means the groups have already been visited before
// Skia paints and the traversal ends without looking up a stale index.
private const val SWING_INTEROP_CONTAINER_TYPE = "SwingInteropContainer"

@OptIn(ExperimentalComposeUiApi::class)
internal fun devEcoComposePanel(content: @Composable () -> Unit): JComponent =
    createDevEcoComposePanel(content, disposeOnRemove = true)

@OptIn(ExperimentalComposeUiApi::class)
internal fun retainedDevEcoComposePanel(content: @Composable () -> Unit): JComponent = createDevEcoComposePanel(
    content,
    disposeOnRemove = false,
)

@OptIn(ExperimentalComposeUiApi::class)
private fun createDevEcoComposePanel(content: @Composable () -> Unit, disposeOnRemove: Boolean): JComponent {
    lateinit var composePanel: ComposePanel
    val panel = JewelComposePanel(config = {
        composePanel = this
        isDisposeOnRemove = disposeOnRemove
    }) {
        // One overlay state per panel: composer completion popups render inside
        // this panel instead of their own top-level window, which on Windows
        // would capture the AWT input method context and starve the composer's
        // IME while a popup is open.
        val popupOverlay = androidx.compose.runtime.remember { ComposerPopupOverlayState() }
        CompositionLocalProvider(
            LocalDevEcoComposeFocusLost provides false,
            LocalComposePanel provides composePanel,
            LocalComposerPopupOverlay provides popupOverlay,
        ) {
            Box(Modifier.fillMaxSize().then(composerPopupOutsidePressModifier(popupOverlay))) {
                content()
                ComposerPopupOverlayHost()
            }
        }
    }
    installComposerPasteDispatcher(panel)
    return ComposeInteropPlacementBarrier(panel) {
        placeComposeInteropAbove(composePanel)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun placeComposeInteropAbove(panel: ComposePanel): Boolean {
    val interopContainer = findFieldValue(panel, "ComposeContainer")
        ?.let { findFieldValue(it, "ComposeSceneMediator") }
        ?.let { findFieldValue(it, SWING_INTEROP_CONTAINER_TYPE) }
        ?: return false
    return placeSwingInteropAbove(interopContainer)
}

internal fun placeSwingInteropAbove(interopContainer: Any): Boolean = runCatching {
    val setter = interopContainer.javaClass.methods.firstOrNull {
        it.name == "setPlaceInteropAbove" &&
            it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
    }
    if (setter != null) {
        setter.invoke(interopContainer, true)
    } else {
        val field = findField(interopContainer.javaClass, "placeInteropAbove") ?: return@runCatching false
        if (!field.getBoolean(interopContainer)) {
            field.setBoolean(interopContainer, true)
            findMethod(interopContainer.javaClass, "updateInteropComponentsOrder")?.invoke(interopContainer)
        }
    }
    val flushedUpdates = flushSwingInteropUpdates(interopContainer)
    val reorderedComponents = placeInteropComponentsFirstInPaintOrder(interopContainer)
    flushedUpdates || reorderedComponents
}.getOrDefault(false)

private fun flushSwingInteropUpdates(interopContainer: Any): Boolean = runCatching {
    val postponing = interopContainer.javaClass.methods.firstOrNull {
        it.name == "postponingExecutingScheduledUpdates" && it.parameterCount == 1
    }
    if (postponing != null) {
        val noop: () -> Unit = {}
        postponing.invoke(interopContainer, noop)
        return@runCatching true
    }
    findMethod(interopContainer.javaClass, "executeScheduledUpdates")?.invoke(interopContainer) != null
}.getOrDefault(false)

// New interop groups can be installed after setPlaceInteropAbove(true) has
// already run. Force the actual Swing children into the order required by
// JComponent's backward paint traversal before that traversal starts.
private fun placeInteropComponentsFirstInPaintOrder(interopContainer: Any): Boolean = runCatching {
    val root = findMethod(interopContainer.javaClass, "getRoot")?.invoke(interopContainer) as? Container
        ?: return@runCatching false
    val interopComponents = findField(interopContainer.javaClass, "interopComponents")?.get(interopContainer)
        as? Map<*, *>
        ?: return@runCatching false
    val components = root.components
    val interopGroups = components.filter { interopComponents.containsKey(it) }
    if (interopGroups.isEmpty()) return@runCatching false
    val desiredOrder = components.filterNot { interopComponents.containsKey(it) } + interopGroups
    if (components.asList() == desiredOrder) return@runCatching false

    for (index in desiredOrder.lastIndex downTo desiredOrder.size - interopGroups.size) {
        val component = desiredOrder[index]
        if (root.getComponent(index) !== component) root.setComponentZOrder(component, index)
    }
    true
}.getOrDefault(false)

internal fun findFieldValue(owner: Any, typeSimpleName: String): Any? = runCatching {
    var type: Class<*>? = owner.javaClass
    while (type != null) {
        val field = type.declaredFields.firstOrNull { it.type.simpleName == typeSimpleName }
        if (field != null) {
            field.isAccessible = true
            return@runCatching field.get(owner)
        }
        type = type.superclass
    }
    null
}.getOrNull()

private fun findField(type: Class<*>, name: String): java.lang.reflect.Field? {
    var current: Class<*>? = type
    while (current != null) {
        current.declaredFields.firstOrNull { it.name == name }?.let {
            it.isAccessible = true
            return it
        }
        current = current.superclass
    }
    return null
}

private fun findMethod(type: Class<*>, name: String): java.lang.reflect.Method? =
    type.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 0 }?.also {
        it.isAccessible = true
    }

internal class ComposeInteropPlacementBarrier(panel: JComponent, private val placeInteropAbove: () -> Boolean) :
    JPanel(BorderLayout()) {
    init {
        isOpaque = false
        add(panel, BorderLayout.CENTER)
        panel.background = background
        addPropertyChangeListener("background") { panel.background = background }
    }

    override fun paintChildren(graphics: Graphics) {
        // Tab remounts schedule new interop updates after the initial placement.
        // Apply the order and drain them before every child-paint traversal.
        placeInteropAbove()
        super.paintChildren(graphics)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun disposeDevEcoComposePanel(panel: JComponent) {
    UIUtil.invokeAndWaitIfNeeded {
        forEachComposePanel(panel) { it.dispose() }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun forEachComposePanel(component: Component, action: (ComposePanel) -> Unit) {
    if (component is ComposePanel) {
        action(component)
        return
    }
    if (component is Container) {
        component.components.forEach { forEachComposePanel(it, action) }
    }
}
