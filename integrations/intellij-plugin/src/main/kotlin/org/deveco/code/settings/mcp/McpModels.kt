package org.deveco.code.settings.mcp

import com.intellij.ui.JBColor
import org.deveco.code.MyMessageBundle
import java.awt.Color
import java.awt.Component
import java.awt.Graphics2D
import javax.swing.Icon

/**
 * Display model for one server row in the MCP settings list (immutable).
 *
 * §5 staging display rules: the checkbox and second-line text follow the
 * staged intent ([checkboxSelected] / [pendingToggle]), while the status dot
 * always shows the runtime truth ([status]).
 */
data class McpRow(
    val name: String,
    /** File-truth enabled state. */
    val enabled: Boolean,
    /** What the checkbox shows: staged intent when present, else file truth. */
    val checkboxSelected: Boolean = enabled,
    /** True when the staged intent differs from the file truth. */
    val pendingToggle: Boolean = false,
    /** Optimistic in-flight connect (after retry); shows 「连接中…」. */
    val connecting: Boolean = false,
    val status: String?,
    val statusError: String? = null,
    val overridden: Boolean = false,
    val scope: String = "global",
    /** Tool count once tools were fetched (selection-driven); null = unknown. */
    val totalToolsCount: Int? = null,
) {
    val connected: Boolean get() = status == McpStatuses.CONNECTED

    /** FR-8: the server requires OAuth; the detail area shows the 「去认证」 guidance. */
    val needsAuth: Boolean get() = status == McpStatuses.NEEDS_AUTH

    /** FR-8: OAuth client registration (clientId) missing — config guidance, no browser flow. */
    val needsClientRegistration: Boolean get() = status == McpStatuses.NEEDS_CLIENT_REGISTRATION

    /** failed / needs_auth / needs_client_registration all render the red state. */
    val failedLike: Boolean
        get() = status == McpStatuses.FAILED ||
            status == McpStatuses.NEEDS_AUTH ||
            status == McpStatuses.NEEDS_CLIENT_REGISTRATION

    /** Second-line status text, design doc §13.4 + §5 staging rules. */
    fun statusText(): String = when {
        connecting -> MyMessageBundle.message("settings.mcp.status.connecting")

        !checkboxSelected -> MyMessageBundle.message("settings.mcp.status.disabled")

        pendingToggle -> MyMessageBundle.message("settings.mcp.status.pendingEnable")

        connected -> totalToolsCount?.let {
            MyMessageBundle.message("settings.mcp.status.connectedTools", it)
        } ?: MyMessageBundle.message("settings.mcp.status.connected")

        needsAuth -> MyMessageBundle.message("settings.mcp.status.needsAuth")

        needsClientRegistration -> MyMessageBundle.message("settings.mcp.status.needsClientRegistration")

        failedLike -> MyMessageBundle.message("settings.mcp.status.failed")

        // Checked (the enable intent was submitted) but the runtime still
        // reports neither connected nor failed — the backend is mid
        // re-connect after the toggle; mirror the detail panel's connecting
        // state instead of the stale "not enabled".
        else -> MyMessageBundle.message("settings.mcp.status.connecting")
    }
}

object McpStatuses {
    const val CONNECTED = "connected"
    const val FAILED = "failed"
    const val DISABLED = "disabled"
    const val NEEDS_AUTH = "needs_auth"
    const val NEEDS_CLIENT_REGISTRATION = "needs_client_registration"

    /** Link blue, same value as the model settings page's LINK_COLOR. */
    val LINK: JBColor = JBColor(Color(0x2476E0), Color(0x5893F5))
}

/** UCD spec: 32×32 slot, colored rounded square 28×28 with 2px margins,
 *  radius 4, bold white initial centered — mcp工具.svg treatment. */
internal class LetterAvatar(private val name: String) : Icon {
    private val letter = name.take(1).uppercase().ifEmpty { "?" }
    private val color = AVATAR_COLORS[Math.floorMod(name.hashCode(), AVATAR_COLORS.size)]

    override fun getIconWidth(): Int = 32
    override fun getIconHeight(): Int = 32

    override fun paintIcon(c: Component?, g: java.awt.Graphics, x: Int, y: Int) {
        val g2 = g as Graphics2D
        g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(
            java.awt.RenderingHints.KEY_TEXT_ANTIALIASING,
            java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON,
        )
        g2.setRenderingHint(java.awt.RenderingHints.KEY_STROKE_CONTROL, java.awt.RenderingHints.VALUE_STROKE_PURE)
        g2.color = color
        g2.fillRoundRect(x + 2, y + 2, 28, 28, 8, 8)
        g2.color = Color.WHITE
        g2.font = g2.font.deriveFont(java.awt.Font.BOLD, 16f)
        val fm = g2.fontMetrics
        g2.drawString(letter, x + 2 + (28 - fm.stringWidth(letter)) / 2, y + 2 + (28 + fm.ascent - fm.descent) / 2)
    }

    companion object {
        // Saturated palette incl. the design sample orange (224,136,85);
        // readable with a white glyph in both light and dark themes.
        private val AVATAR_COLORS = listOf(
            Color(0xE08855),
            Color(0x4C8DF6),
            Color(0x53A551),
            Color(0x9C6ADE),
            Color(0xE0535F),
            Color(0x00A9A9),
            Color(0xE0A93F),
            Color(0x7A8AF6),
        )
    }
}
