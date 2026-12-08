package org.deveco.code.session.ui.composer

import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.HierarchyEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities

/** Bridges the composer's image paste to the AWT key pipeline.
 *
 * Compose Desktop handles the platform paste shortcut (⌘V / Ctrl+V) itself and
 * feeds the clipboard text to the focused text field before the scene's preview
 * key handlers see the letter keydown — on macOS the composer's `onPreviewKeyEvent`
 * only observes the bare ⌘ press. Intercepting the AWT event keeps the image path
 * ahead of that built-in text paste while still letting text fall through. */
internal object ComposerPasteHub {
    private var token: Any? = null
    private var handler: (() -> Boolean)? = null

    fun activate(token: Any, handler: () -> Boolean) {
        this.token = token
        this.handler = handler
    }

    fun deactivate(token: Any) {
        if (this.token !== token) return
        this.token = null
        handler = null
    }

    fun paste(): Boolean = handler?.invoke() ?: false
}

/** Installs the ⌘V/Ctrl+V interceptor for one Compose host. The dispatcher is
 * registered only while the panel is showing so hidden tool window tabs and
 * closed editor tabs leave no global hook behind. */
internal fun installComposerPasteDispatcher(panel: JComponent) {
    val dispatcher = KeyEventDispatcher { event ->
        if (event.id != KeyEvent.KEY_PRESSED || event.keyCode != KeyEvent.VK_V) return@KeyEventDispatcher false
        val modifiers = event.modifiersEx
        if (modifiers and (InputEvent.META_DOWN_MASK or InputEvent.CTRL_DOWN_MASK) == 0) {
            return@KeyEventDispatcher false
        }
        if (modifiers and (InputEvent.SHIFT_DOWN_MASK or InputEvent.ALT_DOWN_MASK) != 0) {
            return@KeyEventDispatcher false
        }
        val source = event.component ?: return@KeyEventDispatcher false
        if (!SwingUtilities.isDescendingFrom(source, panel)) return@KeyEventDispatcher false
        if (!ComposerPasteHub.paste()) return@KeyEventDispatcher false
        event.consume()
        true
    }
    val focusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
    var installed = false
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
    panel.addHierarchyListener { event ->
        if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) sync()
    }
    sync()
}
