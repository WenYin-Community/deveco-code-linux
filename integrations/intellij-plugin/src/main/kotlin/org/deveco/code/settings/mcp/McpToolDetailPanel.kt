package org.deveco.code.settings.mcp

import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.DevEcoHttpApi
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Box
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.SwingConstants
import javax.swing.border.Border
import javax.swing.border.EmptyBorder

/**
 * Right-side detail panel, design doc FR-7: tool list for a connected
 * server — one flat row per tool (icon + name; UCD 2026-11-19 revision: no
 * expand/collapse, no descriptions, no separators, no row background, and
 * the icons align with the 「MCP 工具」 title's left edge) — or the guidance
 * states (「MCP暂未启用」 / connection-failed links / connecting /
 * unreachable / FR-8 needs-auth and authenticating links). The 「MCP 工具」
 * title only shows in the tool-list state (v1.10).
 *
 * Every swap carries a state signature; a rebuild with the same signature is
 * skipped. The 2s poll calls these show* methods constantly, and rebuilding
 * every time reset the scroll position.
 */
internal class McpToolDetailPanel(
    private val onCheckConfig: () -> Unit,
    private val onReconnect: () -> Unit,
    private val onAdd: () -> Unit,
    private val onAuthenticate: () -> Unit,
    private val onCancelAuthenticate: () -> Unit,
) {
    private val root = JPanel(BorderLayout())
    private val centerHolder = JPanel(BorderLayout())
    private var lastSignature: String? = null

    val component: JComponent = root

    init {
        root.add(centerHolder, BorderLayout.CENTER)
        // Borderless like the built-in Plugins page detail: the left list's own
        // border draws the single divider; a second border here doubled the line.
        showNoSelection()
    }

    fun showUnreachable() = swap(
        "unreachable",
        centeredGuidance(guidanceLabel(MyMessageBundle.message("settings.mcp.backend.unreachable"))),
    )

    /** UCD: no servers at all — "暂无工具" over the clickable blue "去添加". */
    fun showEmptyAdd() {
        val panel = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            border = EmptyBorder(20, 20, 20, 20)
        }
        val title = JBLabel(MyMessageBundle.message("settings.mcp.empty.title")).apply {
            alignmentX = java.awt.Component.CENTER_ALIGNMENT
            horizontalAlignment = SwingConstants.CENTER
            foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
        }
        val add = JBLabel(MyMessageBundle.message("settings.mcp.empty.action")).apply {
            alignmentX = java.awt.Component.CENTER_ALIGNMENT
            horizontalAlignment = SwingConstants.CENTER
            foreground = McpStatuses.LINK
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) = onAdd()
            })
        }
        panel.add(javax.swing.Box.createVerticalGlue())
        panel.add(title)
        panel.add(javax.swing.Box.createVerticalStrut(6))
        panel.add(add)
        panel.add(javax.swing.Box.createVerticalGlue())
        swap("empty-add", panel)
    }

    /** Fetch failed while the backend itself is reachable (e.g. HTTP 404 from a backend without the MCP endpoints). */
    fun showLoadError(error: String?) {
        val children = mutableListOf<java.awt.Component>(
            guidanceLabel(MyMessageBundle.message("settings.mcp.loadError.title")),
        )
        if (!error.isNullOrBlank()) {
            children.add(errorDetailLabel(error))
        }
        swap("load-error:$error", centeredGuidance(*children.toTypedArray()))
    }

    fun showNoSelection() = swap(
        "no-selection",
        centeredGuidance(guidanceLabel(MyMessageBundle.message("settings.mcp.panel.noSelection"))),
    )

    /** First-connect loading state, aligned with the model settings page:
     *  the detail area stays BLANK while the left list shows "MCP服务加载
     *  中..." in place of the list — no spinner, no banner. Data arrives →
     *  normal flow; genuinely broken backend → unreachable banner. */
    fun showPanelLoading() = swap("panel-loading", JPanel())

    fun showNotEnabled() =
        swap("not-enabled", centeredGuidance(guidanceLabel(MyMessageBundle.message("settings.mcp.panel.notEnabled"))))

    fun showConnecting() =
        swap("connecting", centeredGuidance(guidanceLabel(MyMessageBundle.message("settings.mcp.status.connecting"))))

    /** The active search filtered out every tool of the selected server —
     *  distinct from the server genuinely having no tools. */
    fun showNoMatch() = swap(
        "no-match",
        centeredGuidance(guidanceLabel(MyMessageBundle.message("settings.mcp.empty.noMatch"))),
    )

    /** Tool fetch failed while the server itself is connected; the 2s poll
     *  owns the retry, so no retry link is offered. */
    fun showToolsLoadError() = swap(
        "tools-load-error",
        centeredGuidance(guidanceLabel(MyMessageBundle.message("settings.mcp.panel.toolsLoadError"))),
    )

    fun showFailed(error: String?) {
        // UCD FR-6: the guidance sentence with inline blue links (检查配置 opens
        // the edit dialog, 重新连接 reconnects), centered; the backend error
        // detail below (if present).
        val sentence = guidanceSentence(
            JBLabel(MyMessageBundle.message("settings.mcp.panel.failedPrefix")),
            linkLabel(MyMessageBundle.message("settings.mcp.panel.failedEdit")) { onCheckConfig() },
            JBLabel(MyMessageBundle.message("settings.mcp.panel.failedOr")),
            linkLabel(MyMessageBundle.message("settings.mcp.panel.failedRetry")) { onReconnect() },
        )
        val children = mutableListOf<java.awt.Component>(sentence)
        if (!error.isNullOrBlank()) {
            children.add(errorDetailLabel(error))
        }
        swap("failed:$error", centeredGuidance(*children.toTypedArray()))
    }

    /** FR-8: the server requires OAuth — guidance with the 「去认证」 link. */
    fun showNeedsAuth(error: String?) {
        val children = mutableListOf<Component>(
            guidanceSentence(
                guidanceLabel(MyMessageBundle.message("settings.mcp.auth.needsAuth")),
                linkLabel(MyMessageBundle.message("settings.mcp.auth.authenticate")) { onAuthenticate() },
            ),
        )
        if (!error.isNullOrBlank()) {
            children.add(errorDetailLabel(error))
        }
        swap("needs-auth:$error", centeredGuidance(*children.toTypedArray()))
    }

    /** FR-8: needs_client_registration — point at the config, no browser flow;
     *  the backend's clientId error detail shows below (if present). */
    fun showNeedsClientRegistration(error: String?) {
        val children = mutableListOf<Component>(
            guidanceSentence(
                guidanceLabel(MyMessageBundle.message("settings.mcp.auth.needsClientRegistration")),
                linkLabel(MyMessageBundle.message("settings.mcp.panel.failedEdit")) { onCheckConfig() },
            ),
        )
        if (!error.isNullOrBlank()) {
            children.add(errorDetailLabel(error))
        }
        swap("needs-client-registration:$error", centeredGuidance(*children.toTypedArray()))
    }

    /** v1.12: the global entry is shadowed by a same-name project entry — its
     *  actions are disabled, so the marker text replaces the failed-state
     *  links; the backend error detail shows below (if present). */
    fun showOverridden(error: String?) {
        val children = mutableListOf<Component>(
            guidanceLabel(MyMessageBundle.message("settings.mcp.override.marker")),
        )
        if (!error.isNullOrBlank()) {
            children.add(errorDetailLabel(error))
        }
        swap("overridden:$error", centeredGuidance(*children.toTypedArray()))
    }

    /** FR-8: the auto flow is waiting for the user to finish in the browser. */
    fun showAuthenticating() = swap(
        "authenticating",
        centeredGuidance(
            guidanceSentence(
                guidanceLabel(MyMessageBundle.message("settings.mcp.auth.waiting")),
                linkLabel(MyMessageBundle.message("settings.mcp.auth.cancel")) { onCancelAuthenticate() },
            ),
        ),
    )

    fun showTools(serverName: String, tools: DevEcoHttpApi.McpToolsResponse) {
        val signature = toolsSignature(serverName, tools)
        if (signature == lastSignature) return
        if (tools.tools.isEmpty()) {
            swap(signature, centeredGuidance(guidanceLabel(MyMessageBundle.message("settings.mcp.panel.noTools"))))
            return
        }
        val listPanel = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            // UCD: no side inset — the rows sit flush at the scroll content's
            // left, so each row's tool icon lines up with the 「MCP 工具」
            // title's left edge; the rows carry no background, so there is
            // no card edge to inset from.
        }
        for (tool in tools.tools) {
            listPanel.add(ToolEntry(tool))
            listPanel.add(Box.createVerticalStrut(4))
        }
        // NORTH slot: with extra viewport height the Y-BoxLayout would stretch
        // the rows with blank space below; pinning the list to the holder's
        // top leaves the surplus as plain background (see topPinnedScrollable).
        val listHolder = topPinnedScrollable(listPanel)
        val north = JPanel(BorderLayout()).apply {
            val title = JBLabel(MyMessageBundle.message("settings.mcp.panel.toolsTitle")).apply {
                font = font.deriveFont(Font.BOLD, 13f)
                // UCD: 8px vertical gap between the title block and the first
                // tool row (the scroll area adds no top inset).
                border = EmptyBorder(0, 20, 8, 0)
            }
            add(title, BorderLayout.CENTER)
        }
        val holder = JPanel(BorderLayout())
        holder.add(north, BorderLayout.NORTH)
        // UCD alignment: the tool rows start at the 「MCP 工具」 title (20px)
        // and their right edge is flush with the search field above (0 inset).
        holder.add(listScroll(listHolder, EmptyBorder(0, 20, 8, 0)), BorderLayout.CENTER)
        swap(signature, holder)
    }

    /** Rebuild only when the state actually changed; keeps scroll position
     *  across the 2s poll. */
    private fun swap(signature: String, component: JComponent) {
        if (signature == lastSignature) return
        lastSignature = signature
        centerHolder.removeAll()
        centerHolder.add(component, BorderLayout.CENTER)
        centerHolder.revalidate()
        centerHolder.repaint()
    }

    /** Only the rendered state is signed — descriptions, parameters and
     *  enabled flags are no longer displayed, so changes to them must not
     *  reset the scroll position. */
    private fun toolsSignature(serverName: String, tools: DevEcoHttpApi.McpToolsResponse): String =
        "tools:$serverName\u0000" + tools.tools.joinToString("\u0001") { it.name }

    /**
     * A plain scroll pane with the scrollbar ALWAYS shown: the viewport width
     * is then CONSTANT and the bar itself never pops in/out of existence —
     * while the list fits, the bar stays as a thin disabled track. Plain-
     * JPanel views also need an explicit unit increment (no Scrollable →
     * JScrollBar's 1px default made the wheel look dead); the listHolder
     * provides one as a Scrollable. Horizontal scrolling stays disabled.
     */
    /**
     * Scrollable holder pinning [content] to the viewport's TOP at its
     * preferred height: JViewport stretches a plain JPanel view to the full
     * viewport height, and the Y-BoxLayout then spreads its rows apart over
     * the whole height (title at the top, the action links pushed to the
     * very bottom). NORTH-pinning keeps the stack compact; overflowing
     * content still scrolls. The tools list uses the same holder — the
     * viewport HEIGHT is capped there so the settings page never grows its
     * own second scrollbar next to ours.
     */
    private fun topPinnedScrollable(content: JComponent): JComponent =
        object : JPanel(BorderLayout()), javax.swing.Scrollable {
            init {
                add(content, BorderLayout.NORTH)
            }

            override fun getPreferredScrollableViewportSize(): Dimension = Dimension(0, PREFERRED_VIEWPORT_HEIGHT)

            override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
                WHEEL_UNIT

            override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
                visibleRect.height

            override fun getScrollableTracksViewportWidth(): Boolean = true

            override fun getScrollableTracksViewportHeight(): Boolean = false
        }

    private fun listScroll(view: JComponent, border: Border): JScrollPane = JScrollPane(view).apply {
        this.border = border
        verticalScrollBarPolicy = JScrollPane.VERTICAL_SCROLLBAR_ALWAYS
        horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        verticalScrollBar.unitIncrement = WHEEL_UNIT
    }

    /** Shared guidance layout: vertically + horizontally centered (matches
     *  the empty-add and failed guidance states and the platform empty-list
     *  convention). Children stack description-first, links below. */
    private fun centeredGuidance(vararg children: java.awt.Component): JPanel = JPanel().apply {
        layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
        border = EmptyBorder(20, 20, 20, 20)
        add(javax.swing.Box.createVerticalGlue())
        for (child in children) {
            // Pin the vertical size: BoxLayout would otherwise stretch the
            // labels/rows to fill the panel (their max height is unbounded),
            // spreading the text lines far apart. Extra space goes to the
            // glues, which center the block vertically instead.
            child.maximumSize = Dimension(Integer.MAX_VALUE, child.preferredSize.height)
            (child as? JComponent)?.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT)
            add(child)
        }
        add(javax.swing.Box.createVerticalGlue())
    }

    /** One centered guidance sentence with inline blue links (UCD FR-6).
     *  FlowLayout keeps the sentence on one line; the 5px gaps separate the
     *  text from the links without baking edge spaces into the bundle
     *  values. */
    private fun guidanceSentence(vararg parts: java.awt.Component): JPanel =
        JPanel(java.awt.FlowLayout(java.awt.FlowLayout.CENTER, 5, 0)).apply {
            isOpaque = false
            for (part in parts) add(part)
        }

    /** Dim backend-error detail line under a centered guidance sentence.
     *  BoxLayout stretches the label to the full row width, so without an
     *  explicit center alignment the text draws at the panel's left edge and
     *  staggers against the centered sentence above. */
    private fun errorDetailLabel(error: String): JBLabel = JBLabel(error).apply {
        horizontalAlignment = SwingConstants.CENTER
        foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
        toolTipText = error
    }

    private fun guidanceLabel(text: String): JComponent = JBLabel(text).apply {
        horizontalAlignment = SwingConstants.CENTER
        foreground = JBColor.namedColor("Label.infoForeground", 0x6C707E)
    }

    private fun linkLabel(text: String, onClick: () -> Unit): JBLabel = JBLabel(text).apply {
        foreground = McpStatuses.LINK
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = onClick()
        })
    }

    /** Flat tool row (UCD): themed tool icon + a selectable bold name on a
     *  single line. Overlong names truncate head-first with an ellipsis and
     *  show the full name in a line-wrapped tooltip. The name is a
     *  non-editable, non-scrolling text field (labels cannot select text,
     *  and a plain text field scrolls its head out of view whenever the
     *  caret moves — the scroll is pinned off): drag-select + Ctrl+C copies
     *  the visible part, double-clicking anywhere on the row copies the
     *  full name. No row background — the row reads as a plain list line,
     *  and it starts flush at the list's left so the icon lines up with the
     *  「MCP 工具」 title's left edge. */
    private inner class ToolEntry(private val tool: DevEcoHttpApi.McpToolInfo) : JPanel() {
        private val nameField = object : javax.swing.JTextField(tool.name) {
            override fun updateUI() {
                super.updateUI()
                // The LaF installs its own TextField.margin during updateUI
                // (which runs at construction and on every addNotify) —
                // re-assert the zero margin or the squeezed row clips the
                // descenders of y/q in the name.
                margin = java.awt.Insets(0, 0, 0, 0)
            }

            override fun scrollRectToVisible(rect: Rectangle) {
                // Pinned: the display text is ellipsis-truncated to fit this
                // field, so caret moves (double-click, clicks) must never
                // scroll the head of the name out of view.
            }
        }.apply {
            isOpaque = false
            isEditable = false
            border = EmptyBorder(0, 0, 0, 0)
            font = font.deriveFont(Font.BOLD, 12f)
            foreground = JBColor.foreground()
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2) copyName()
                }
            })
            addComponentListener(object : java.awt.event.ComponentAdapter() {
                override fun componentResized(e: java.awt.event.ComponentEvent) = updateDisplay()
            })
        }

        init {
            isOpaque = false
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS)
            // UCD row height: 26 design px (2026-11-20: 24 → 26 — the
            // selectable text field needs its full font metrics ≈17px and 24
            // left the descenders (y, q) flush with the row boundary), JBUI-
            // scaled so the row grows with the IDE font zoom. 2px vertical
            // padding leaves 22 design px for the text.
            border = EmptyBorder(JBUI.scale(2), 0, JBUI.scale(2), 0)
            preferredSize = Dimension(Integer.MAX_VALUE, ROW_HEIGHT)
            maximumSize = Dimension(Integer.MAX_VALUE, ROW_HEIGHT)
            alignmentX = java.awt.Component.LEFT_ALIGNMENT
            add(JBLabel(themedToolIcon()))
            add(Box.createHorizontalStrut(4))
            add(nameField)
            // Pin the view at the text start whenever there is no selection:
            // the caret's own scrollRectToVisible would otherwise cut the
            // head of the truncated name after clicks/double-clicks. While a
            // selection exists the caret is left alone so dragging still works.
            nameField.addCaretListener {
                if (nameField.selectionStart == nameField.selectionEnd && nameField.caretPosition != 0) {
                    nameField.caretPosition = 0
                }
            }
            // Double-click on the row chrome (icon, padding) copies too —
            // mouse events do not bubble, so the row needs its own listener.
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2) copyName()
                }
            })
        }

        private fun copyName() {
            // Always the full name — the field may display the ellipsis-
            // truncated text.
            com.intellij.openapi.ide.CopyPasteManager.getInstance()
                .setContents(java.awt.datatransfer.StringSelection(tool.name))
        }

        /** Head-first ellipsis truncation + wrapped tooltip, recomputed on
         *  field resize: the width decides whether the name fits. A plain
         *  overlong text field scrolls its tail into view (head cut) instead
         *  of ellipsizing, so the display text is replaced with the truncated
         *  form. The tooltip is HTML with a fixed body width so it wraps
         *  into multiple lines instead of one endless row. */
        private fun updateDisplay() {
            val avail = nameField.width
            if (avail <= 0) return
            val fm = nameField.getFontMetrics(nameField.font)
            // TRUNCATION_SLACK: integer font metrics under-measure the
            // fractional-advance rendering (a few px accumulate over 60+
            // chars), and the slack absorbs small caret-scroll offsets —
            // without it the head of the name clipped on page open.
            val fitWidth = avail - TRUNCATION_SLACK
            val shown = if (fm.stringWidth(tool.name) <= fitWidth) {
                tool.name
            } else {
                var n = tool.name.length
                while (n > 1 && fm.stringWidth(tool.name.take(n) + "…") > fitWidth) n--
                tool.name.take(n) + "…"
            }
            if (nameField.text != shown) nameField.text = shown
            nameField.toolTipText = if (shown == tool.name) {
                null
            } else {
                wrappedTooltipHtml(tool.name)
            }
        }

        /** The full-name tooltip, broken into TOOLTIP_WRAP_WIDTH-wide lines.
         *  Swing's HTML renderer only breaks lines at whitespace and tool
         *  names have none — a width style alone still renders one endless
         *  row, so the text is measured and broken with <br> myself (same
         *  approach as the description clamp in the pre-revision design). */
        private fun wrappedTooltipHtml(text: String): String {
            val font = javax.swing.UIManager.getFont("ToolTip.font") ?: nameField.font
            val fm = nameField.getFontMetrics(font)
            val lines = mutableListOf<String>()
            var rest = text
            while (fm.stringWidth(rest) > TOOLTIP_WRAP_WIDTH && rest.length > 1) {
                var n = rest.length
                while (n > 1 && fm.stringWidth(rest.take(n)) > TOOLTIP_WRAP_WIDTH) n--
                lines.add(rest.take(n))
                rest = rest.drop(n)
            }
            lines.add(rest)
            return "<html>" + lines.joinToString("<br>") { escapeHtml(it) } + "</html>"
        }
    }

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    companion object {
        /** UCD: one backgroundless row per tool — 26 design px tall (JBUI-
         *  scaled with the IDE font zoom), tool icons aligned with the
         *  「MCP 工具」 title's left edge, 4px vertical spacing between rows;
         *  the OUTER list is the only scroller. */
        private val ROW_HEIGHT = JBUI.scale(26)

        /** Wrap width of the full-name tooltip's HTML body (design px). */
        private val TOOLTIP_WRAP_WIDTH = JBUI.scale(360)

        /** Integer font metrics under-measure the fractional-advance
         *  rendering; this headroom keeps the truncated name inside the
         *  field width after rendering. */
        private const val TRUNCATION_SLACK = 15

        private val WHEEL_UNIT = JBUI.scale(24)

        /** Cap reported to scroll bars as the preferred viewport height; the
         *  real height comes from the settings panel layout. Without it the
         *  full content height traveled up the preferred-size chain and the
         *  settings page grew its OWN second scrollbar alongside ours (the
         *  "bar jumping between the list edge and the panel edge"). */
        private val PREFERRED_VIEWPORT_HEIGHT = JBUI.scale(400)

        /** Design tool icon (mcp-tool-light/dark), picked per theme. */
        private fun themedToolIcon(): Icon = IconLoader.getIcon(
            if (JBColor.isBright()) "icons/mcp-tool-light.svg" else "icons/mcp-tool-dark.svg",
            McpToolDetailPanel::class.java,
        )
    }
}
