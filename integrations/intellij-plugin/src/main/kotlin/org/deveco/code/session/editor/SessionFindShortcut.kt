package org.deveco.code.session.editor

import com.intellij.openapi.Disposable
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.HierarchyEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities

internal fun handlesSessionFindShortcut(event: KeyEvent, panel: JComponent): Boolean {
    if (event.id != KeyEvent.KEY_PRESSED || event.keyCode != KeyEvent.VK_F) return false
    val modifiers = event.modifiersEx
    if (modifiers and (InputEvent.META_DOWN_MASK or InputEvent.CTRL_DOWN_MASK) == 0) return false
    if (modifiers and (InputEvent.SHIFT_DOWN_MASK or InputEvent.ALT_DOWN_MASK) != 0) return false
    val source = event.component ?: return false
    return SwingUtilities.isDescendingFrom(source, panel)
}

internal fun installSessionFindShortcut(panel: JComponent, onOpenFind: () -> Boolean): Disposable {
    val focusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
    var installed = false
    val dispatcher = KeyEventDispatcher { event ->
        if (!handlesSessionFindShortcut(event, panel) || !onOpenFind()) {
            return@KeyEventDispatcher false
        }
        event.consume()
        true
    }
    fun sync() {
        val shouldInstall = panel.isShowing
        if (shouldInstall && !installed) {
            focusManager.addKeyEventDispatcher(dispatcher)
            installed = true
        } else if (!shouldInstall && installed) {
            focusManager.removeKeyEventDispatcher(dispatcher)
            installed = false
        }
    }
    val hierarchyListener = java.awt.event.HierarchyListener { event ->
        if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) sync()
    }
    panel.addHierarchyListener(hierarchyListener)
    sync()
    return object : Disposable {
        override fun dispose() {
            panel.removeHierarchyListener(hierarchyListener)
            if (installed) {
                focusManager.removeKeyEventDispatcher(dispatcher)
                installed = false
            }
        }
    }
}
