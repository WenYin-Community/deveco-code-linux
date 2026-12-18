package org.deveco.code.session.ui.composer

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import java.awt.Component
import java.awt.Window
import javax.swing.SwingUtilities

/**
 * Windows 11 draws a 1px rounded system border around AWT popup windows even
 * when they have no caption or border styles. The border is outside the
 * Compose cards and shows through the transparent area below the slash detail
 * card. Disable DWM's border color and rounding for the popup HWND.
 */
internal object WindowsPopupBorder {
    private val log = logger<WindowsPopupBorder>()

    private const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
    private const val DWMWCP_DONOTROUND = 1
    private const val DWMWA_BORDER_COLOR = 34
    private const val DWMWA_COLOR_NONE = -2

    private interface DwmApi : Library {
        fun DwmSetWindowAttribute(hwnd: Pointer, attribute: Int, value: IntByReference, size: Int): Int
    }

    private val dwm: DwmApi? by lazy {
        runCatching { Native.load("dwmapi", DwmApi::class.java) }
            .onFailure { log.debug("dwmapi load failed", it) }
            .getOrNull()
    }

    fun removeSystemBorder(component: Component) {
        if (!SystemInfo.isWindows) return
        val window = SwingUtilities.getWindowAncestor(component)
        if (window != null) {
            apply(window)
            return
        }
        SwingUtilities.invokeLater {
            SwingUtilities.getWindowAncestor(component)?.let(::apply)
        }
    }

    private fun apply(window: Window) {
        if (!window.isShowing) return
        val api = dwm ?: return
        runCatching {
            val hwnd = Native.getWindowPointer(window) ?: return
            api.DwmSetWindowAttribute(hwnd, DWMWA_BORDER_COLOR, IntByReference(DWMWA_COLOR_NONE), 4)
            api.DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, IntByReference(DWMWCP_DONOTROUND), 4)
        }.onFailure { log.debug("popup system border removal failed", it) }
    }
}
