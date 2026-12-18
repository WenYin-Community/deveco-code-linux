package org.deveco.code.session.editor

import com.intellij.testFramework.LightPlatformTestCase
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JPanel

class SessionFindShortcutTest : LightPlatformTestCase() {
    fun testHandlesPlainFindShortcutInsidePanel() {
        val panel = JPanel()
        val child = JPanel()
        panel.add(child)

        assertTrue(handlesSessionFindShortcut(keyEvent(child, InputEvent.CTRL_DOWN_MASK), panel))
        assertTrue(handlesSessionFindShortcut(keyEvent(panel, InputEvent.META_DOWN_MASK), panel))
    }

    fun testIgnoresOtherShortcutsAndOtherPanels() {
        val panel = JPanel()
        val otherPanel = JPanel()

        assertFalse(handlesSessionFindShortcut(keyEvent(panel, InputEvent.CTRL_DOWN_MASK), otherPanel))
        assertFalse(
            handlesSessionFindShortcut(keyEvent(panel, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK), panel),
        )
        assertFalse(
            handlesSessionFindShortcut(keyEvent(panel, InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK), panel),
        )
        assertFalse(
            KeyEvent(panel, KeyEvent.KEY_PRESSED, 0, InputEvent.CTRL_DOWN_MASK, KeyEvent.VK_G, KeyEvent.CHAR_UNDEFINED)
                .let { handlesSessionFindShortcut(it, panel) },
        )
        assertFalse(
            KeyEvent(panel, KeyEvent.KEY_RELEASED, 0, InputEvent.CTRL_DOWN_MASK, KeyEvent.VK_F, KeyEvent.CHAR_UNDEFINED)
                .let { handlesSessionFindShortcut(it, panel) },
        )
    }

    private fun keyEvent(source: JPanel, modifiers: Int) =
        KeyEvent(source, KeyEvent.KEY_PRESSED, 0, modifiers, KeyEvent.VK_F, KeyEvent.CHAR_UNDEFINED)
}
