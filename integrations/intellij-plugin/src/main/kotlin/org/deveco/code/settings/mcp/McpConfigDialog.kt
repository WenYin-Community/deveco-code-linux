package org.deveco.code.settings.mcp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.datatransfer.StringSelection
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.border.EmptyBorder

/** JSON result accepted from the dialog (single root key = server name). */
internal data class McpConfigResult(val name: String, val config: JsonObject)

/**
 * Add / edit dialog for one MCP server, design doc FR-3/FR-4 + appendix A:
 * 800x560, monospaced JSON editor with gray sample when empty, copy/format
 * buttons, inline field-path errors, immediate backend save on confirm (v1.9)
 * — backend 400/409 failures stay in the dialog.
 *
 * Box anatomy (single frame, truly floating buttons):
 * - The copy/format strip floats over the editor's top-right corner through
 *   the editor's own internal layered pane (JBScrollPane.setStatusComponent
 *   dispatches into EditorImpl$PanelWithFloatingToolbar — the same slot the
 *   IDE uses for its error/warning counter). Being inside the editor's
 *   component tree, the strip is repainted together with the editor and can
 *   never be erased by editor repaints, and it costs no editor line space —
 *   the JSON text starts at the box top, exactly like the design UCD.
 * - The gray multi-line sample is painted BY the editor as a block inlay
 *   (JsonEditorField): it shows for an empty unfocused editor and disappears
 *   when focus enters, so the caret blinks at the sample's former position.
 * - Prefill and the Format button share one formatter (2-space pretty print
 *   over the whole root object), so editing a tool always opens in the same
 *   layout the Format button produced; the file on disk keeps whatever
 *   layout the backend wrote — the dialog re-formats on open.
 */
internal class McpConfigDialog(
    private val project: Project,
    private val editingName: String?,
    private val editingConfig: JsonObject?,
    /** All existing detail names (global + project) except the row being edited. */
    private val existingNames: Set<String>,
    /** Project-scope names (add against them is blocked with a hint, FR-3). */
    private val projectNames: Set<String>,
) : DialogWrapper(project) {

    private val service = project.getService(AcpClientService::class.java)

    // Explicit light/dark assets per design (mcp-copy-* / mcp-file-types-json-*).
    // JBColor.isBright() is stable for the lifetime of this modal dialog.
    private val copyIcon = IconLoader.getIcon(
        if (JBColor.isBright()) "icons/mcp-copy-light.svg" else "icons/mcp-copy-dark.svg",
        McpConfigDialog::class.java,
    )
    private val formatIcon = IconLoader.getIcon(
        if (JBColor.isBright()) "icons/mcp-file-types-json-light.svg" else "icons/mcp-file-types-json-dark.svg",
        McpConfigDialog::class.java,
    )

    // Copy/format icons grouped in one strip, 66×34 with 4px corners. Design
    // measurements: width 66 = 7 + 5 + 16 + 5 + 5 + 16 + 5 + 7 — two 26px icon
    // cells (5px padding around each 16×16 icon, drawn as the button's click
    // area) side by side with 7px side margins; height 34 = 4 + 26 + 4, the
    // cells vertically centered. The rounded background is self-painted
    // (JBUI's line borders don't round). The strip carries an 8px transparent
    // margin wrapper for the editor's floating layer, whose layout pins the
    // wrapper to the editor's top-right corner — the strip then sits 8px
    // below the top and 8px left of the right edge (UCD). Installed into the
    // editor's internal layered pane by JsonEditorField.onEditorAdded on
    // every editor (re)creation.
    private val buttonStrip = object : JPanel(null) {
        private val copyButton = flatIconButton(copyIcon, "settings.mcp.dialog.copy") { copyText() }
        private val formatButton = flatIconButton(formatIcon, "settings.mcp.dialog.format") { formatJson() }

        init {
            isOpaque = false
            preferredSize = Dimension(STRIP_WIDTH, STRIP_HEIGHT)
            add(copyButton)
            add(formatButton)
        }

        override fun doLayout() {
            copyButton.setBounds(STRIP_CELL_INSET_X, STRIP_CELL_INSET_Y, STRIP_CELL, STRIP_CELL)
            formatButton.setBounds(STRIP_CELL_INSET_X + STRIP_CELL, STRIP_CELL_INSET_Y, STRIP_CELL, STRIP_CELL)
        }

        override fun paintComponent(g: java.awt.Graphics) {
            val g2 = g as java.awt.Graphics2D
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            // Design: light rgba(235,236,240) / dark rgba(57,59,64), 4px corners.
            g2.color = JBColor(Color(0xEBECF0), Color(0x393B40))
            g2.fillRoundRect(0, 0, width - 1, height - 1, STRIP_CORNER_RADIUS * 2, STRIP_CORNER_RADIUS * 2)
            g2.color = JBColor.border()
            g2.drawRoundRect(0, 0, width - 1, height - 1, STRIP_CORNER_RADIUS * 2, STRIP_CORNER_RADIUS * 2)
            super.paintComponent(g)
        }
    }

    // Transparent margin around the strip for the editor's floating layer,
    // which pins this wrapper to the EDITOR AREA's top-right corner. The UCD's
    // 8px gap is measured from the BOX edge, but the editor field's
    // empty(4, 8, 4, 8) border already insets the editor area by 8px
    // horizontally and 4px vertically inside the box — so the wrapper only
    // adds what remains: 0px on the right (8 - 8) and 4px on top (8 - 4),
    // putting the strip exactly 8px from the box's top and right edges.
    private val buttonStripWithMargin = object : JPanel(null) {
        init {
            isOpaque = false
            preferredSize = Dimension(STRIP_WIDTH, STRIP_HEIGHT + STRIP_TOP_MARGIN)
            add(buttonStrip)
        }

        override fun doLayout() {
            buttonStrip.setBounds(0, STRIP_TOP_MARGIN, STRIP_WIDTH, STRIP_HEIGHT)
        }
    }

    // Multiline IntelliJ editor with the JSON file type: real syntax and
    // semantic highlighting (squiggles on invalid JSON) for the config box.
    private val editor = JsonEditorField(project) { buttonStripWithMargin }
    private val errorLabel = JBLabel()
    private val errorRow = JPanel(BorderLayout()).apply {
        add(errorLabel, BorderLayout.CENTER)
        isVisible = false
    }
    private var saveError: String? = null

    /** Focus target on dialog open for add mode (see createSouthPanel). */
    private var initialFocusTarget: JComponent? = null

    /** One-shot guard for [reassertInitialFocusOnActivation]. */
    private var initialFocusReasserted = false

    /** Clicks on dialog chrome (outer margins, button-row gaps) hand focus
     *  to the cancel button so the empty editor's sample comes back. */
    private val releaseEditorFocus = object : java.awt.event.MouseAdapter() {
        override fun mousePressed(e: java.awt.event.MouseEvent) {
            initialFocusTarget?.requestFocusInWindow()
        }
    }

    val result: McpConfigResult?
        get() = parsedResult

    private var parsedResult: McpConfigResult? = null

    init {
        title = if (editingName == null) {
            MyMessageBundle.message("settings.mcp.dialog.addTitle")
        } else {
            MyMessageBundle.message("settings.mcp.dialog.editTitle")
        }
        init()
        setOKButtonText(
            if (editingName == null) {
                MyMessageBundle.message("settings.mcp.dialog.confirm.add")
            } else {
                MyMessageBundle.message("settings.mcp.dialog.confirm.edit")
            },
        )
        // Prefill the whole root object through the same formatter the
        // Format button uses, so an edited tool opens exactly as it was
        // formatted before saving (the file on disk keeps the backend's layout).
        editor.setText(
            editingConfig
                ?.let {
                    prettyJson.encodeToString(
                        JsonElement.serializer(),
                        buildJsonObject { put(editingName!!, it) },
                    )
                }
                .orEmpty(),
        )
        errorLabel.foreground = JBColor.namedColor("Label.errorForeground", JBColor.RED)
        isOKActionEnabled = editor.text.isNotBlank()
        editor.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = onChanged()
        })
    }

    private fun onChanged() {
        if (editor.text.isNotBlank()) isOKActionEnabled = true
        clearError()
    }

    override fun createContentPaneBorder() = JBUI.Borders.empty(0)

    /**
     * Add mode starts with focus on the cancel button, not on the editor: the
     * sample inlay only shows for an empty UNFOCUSED editor, and the dialog's
     * default focus owner would otherwise be the editor — opening the add
     * dialog would never show the sample. Edit mode has prefilled text (no
     * sample) and keeps the platform default (editor-focused).
     */
    override fun getPreferredFocusedComponent(): JComponent? =
        initialFocusTarget ?: super.getPreferredFocusedComponent()

    override fun createSouthPanel(): JComponent {
        val south = super.createSouthPanel()
        // UCD: 8px between the content box and the confirm/cancel row.
        south.border = EmptyBorder(8, 8, 8, 8)
        if (editingName == null) {
            // OK is disabled while the editor is empty; cancel is the first
            // always-enabled button after it. The buttons live in a nested
            // panel of the south row — search the whole subtree.
            initialFocusTarget = enabledButtons(south).lastOrNull()
            // The button row's margins and the gaps between buttons count as
            // chrome too ("below" the box) — clicks there must also release
            // the editor focus so the sample reappears.
            attachFocusReleaseToChrome(south)
            reassertInitialFocusOnActivation()
        }
        return south
    }

    /** Adds [releaseEditorFocus] to a chrome container and its non-button
     *  descendants; the buttons themselves keep their own click behavior. */
    private fun attachFocusReleaseToChrome(container: java.awt.Container) {
        container.addMouseListener(releaseEditorFocus)
        for (child in container.components) {
            if (child is javax.swing.JButton || child !is java.awt.Container) continue
            attachFocusReleaseToChrome(child)
        }
    }

    /** The platform's one-shot initial focus request can be dropped by macOS
     *  activation timing; re-assert it once the dialog window is activated. */
    private fun reassertInitialFocusOnActivation() {
        window.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowActivated(e: java.awt.event.WindowEvent) {
                if (initialFocusReasserted) return
                ApplicationManager.getApplication().invokeLater(
                    {
                        if (initialFocusTarget?.requestFocusInWindow() == true) {
                            initialFocusReasserted = true
                        }
                    },
                    ModalityState.stateForComponent(window),
                )
            }
        })
    }

    private fun enabledButtons(container: java.awt.Container): List<javax.swing.JButton> =
        container.components.flatMap { child ->
            when (child) {
                is javax.swing.JButton -> if (child.isEnabled) listOf(child) else emptyList()
                is java.awt.Container -> enabledButtons(child)
                else -> emptyList()
            }
        }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(BorderLayout())
        panel.preferredSize = Dimension(DIALOG_WIDTH, DIALOG_HEIGHT - 90)
        // UCD: the content box keeps 20px margins on both sides.
        panel.border = JBUI.Borders.empty(0, 20, 0, 20)

        // The single frame of the box; the editor fills it completely — the
        // copy/format strip floats INSIDE the editor over its top-right corner
        // (installed via the editor's internal layered pane, see
        // JsonEditorField), and the gray sample is painted by the editor as a
        // block inlay, so nothing else overlays the box.
        val contentBox = JPanel(BorderLayout())
        contentBox.border = JBUI.Borders.customLine(JBColor.border(), 1)
        contentBox.background =
            com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme.defaultBackground
        contentBox.add(editor, BorderLayout.CENTER)

        // Clicking the dialog chrome (outer margins) moves focus off the
        // editor so the sample comes back — Swing does not transfer focus on
        // clicks in non-focusable areas. The button row's margins and gaps
        // get the same treatment in createSouthPanel. The listener only fires
        // on the container itself: clicks land on the editor or the buttons,
        // which receive their own events. The window's native title bar
        // ("above" the box) is outside Swing entirely.
        panel.addMouseListener(releaseEditorFocus)

        panel.add(contentBox, BorderLayout.CENTER)
        panel.add(errorRow, BorderLayout.SOUTH)
        return panel
    }

    private fun flatIconButton(icon: Icon, tooltipKey: String, action: () -> Unit): JButton = JButton(icon).apply {
        toolTipText = MyMessageBundle.message(tooltipKey)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        isFocusable = false
        isContentAreaFilled = false
        isBorderPainted = false
        isOpaque = false
        addActionListener { action() }
    }

    private fun showError(text: String) {
        errorLabel.text = text
        errorRow.isVisible = true
    }

    private fun clearError() {
        errorLabel.text = ""
        errorRow.isVisible = false
    }

    private fun iconButton(icon: Icon, tooltipKey: String, action: () -> Unit): JButton = JButton(icon).apply {
        toolTipText = MyMessageBundle.message(tooltipKey)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        isFocusable = false
        addActionListener { action() }
    }

    private fun copyText() {
        val content = editor.text.orEmpty()
        if (content.isNotEmpty()) {
            com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(StringSelection(content))
        }
    }

    private fun formatJson() {
        val parsed = runCatching {
            Json.parseToJsonElement(editor.text)
        }.getOrNull() ?: return // leave as-is; confirm will surface the syntax error
        editor.text = prettyJson.encodeToString(JsonElement.serializer(), parsed)
    }

    override fun doOKAction() {
        val validated = validateInput() ?: return
        if (editingName != null && validated.name != editingName) {
            val rename = com.intellij.openapi.ui.Messages.showYesNoDialog(
                MyMessageBundle.message("settings.mcp.dialog.renameNotice"),
                MyMessageBundle.message("settings.mcp.dialog.editTitle"),
                com.intellij.openapi.ui.Messages.getQuestionIcon(),
            )
            if (rename != com.intellij.openapi.ui.Messages.YES) return
        }
        saveError = null
        // Modal progress on a pooled thread (C1: no EDT IO); dialog stays open on failure.
        ProgressManager.getInstance().runProcessWithProgressSynchronously(
            {
                try {
                    service.putMcp(validated.name, validated.config)
                    if (editingName != null && validated.name != editingName) {
                        // Rename = save the NEW name first, delete the old one
                        // only after the save succeeded: the backend still
                        // validates corners this dialog doesn't mirror, so a
                        // delete-first rename would lose the old config when
                        // the PUT is rejected. A failed delete only leaves the
                        // entry under both names, which the list can clean up.
                        service.deleteMcp(editingName)
                    }
                    parsedResult = validated
                } catch (e: Exception) {
                    saveError = e.message ?: e.javaClass.simpleName
                }
            },
            MyMessageBundle.message("settings.mcp.dialog.saving"),
            false,
            project,
        )
        val saveErrorText = saveError
        if (saveErrorText != null) {
            showError(saveErrorText)
            return
        }
        super.doOKAction()
    }

    /** Local validation per FR-3: returns the parsed result or shows the inline error. */
    private fun validateInput(): McpConfigResult? {
        val text = editor.text.trim()
        if (text.isEmpty()) return null
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse {
            showError(MyMessageBundle.message("settings.mcp.err.json", it.message ?: ""))
            return null
        }
        val entry = root.entries.singleOrNull()
        if (entry == null) {
            showError(MyMessageBundle.message("settings.mcp.err.root"))
            return null
        }
        val name = entry.key.trim()
        if (name.isEmpty()) {
            showError(MyMessageBundle.message("settings.mcp.err.nameEmpty"))
            return null
        }
        if (name == RESERVED_NAME) {
            showError(MyMessageBundle.message("settings.mcp.err.reserved"))
            return null
        }
        collidingNameError(name, editingName, existingNames, projectNames)?.let {
            showError(it)
            return null
        }
        val config = entry.value as? JsonObject ?: run {
            showError(MyMessageBundle.message("settings.mcp.err.root"))
            return null
        }
        val typeError = validateConfig(config)
        if (typeError != null) {
            showError(typeError)
            return null
        }
        return McpConfigResult(name, config)
    }

    companion object {
        private const val DIALOG_WIDTH = 800
        private const val DIALOG_HEIGHT = 560
        private const val STRIP_WIDTH = 66
        private const val STRIP_HEIGHT = 34
        private const val STRIP_CORNER_RADIUS = 4

        /** Wrapper top margin: UCD 8px minus the editor field's 4px top inset. */
        private const val STRIP_TOP_MARGIN = 4

        /** 26×26 icon cell: 5px padding around the 16×16 icon. */
        private const val STRIP_CELL = 26

        /** 7 = 1px border + 6px margin; 4 = 1px border + 3px margin. */
        private const val STRIP_CELL_INSET_X = 7
        private const val STRIP_CELL_INSET_Y = 4
        const val RESERVED_NAME = "ide"

        /** One formatter for prefill and the Format button (2-space indent,
         *  the design sample's layout), so a saved-then-reopened tool opens
         *  exactly as it was formatted. */
        private val prettyJson = Json {
            prettyPrint = true
            prettyPrintIndent = "  "
        }

        /** Name-collision check (FR-3), extracted for testing. The
         *  project-shadow hint is checked FIRST: every project name is also
         *  present in existingNames (both sets come from the same detail
         *  snapshot), so a duplicate-first order would swallow the specific
         *  shadow guidance and leave the shadow branch unreachable. */
        internal fun collidingNameError(
            name: String,
            editingName: String?,
            existingNames: Set<String>,
            projectNames: Set<String>,
        ): String? {
            if (name == editingName) return null
            if (name in projectNames) return MyMessageBundle.message("settings.mcp.err.projectShadow")
            if (name in existingNames) return MyMessageBundle.message("settings.mcp.err.duplicate")
            return null
        }

        /** Field-level checks layered over the schema (FR-3 / §17.2-2). */
        internal fun validateConfig(config: JsonObject): String? {
            val type = (config["type"] as? JsonPrimitive)?.content
            if (type != "local" && type != "remote") {
                return MyMessageBundle.message("settings.mcp.err.type")
            }
            if (type == "local") {
                val command = config["command"] as? JsonArray
                    ?: return MyMessageBundle.message("settings.mcp.err.command")
                if (command.isEmpty() || command.any { it !is JsonPrimitive || !it.isString || it.content.isBlank() }) {
                    return MyMessageBundle.message("settings.mcp.err.command")
                }
            } else {
                val url = (config["url"] as? JsonPrimitive)?.content
                // Backend schema (URL.canParse) rejects relative addresses —
                // align locally so the dialog blocks what the backend would
                // 400 instead of accepting it here.
                if (url.isNullOrBlank() || runCatching { java.net.URI(url) }.getOrNull()?.isAbsolute != true) {
                    return MyMessageBundle.message("settings.mcp.err.url")
                }
            }
            config["timeout"]?.let {
                // Backend schema is a positive integer (PositiveInt); a numeric
                // STRING passes toLongOrNull but is rejected there — align.
                if (it !is JsonPrimitive || it.isString) return MyMessageBundle.message("settings.mcp.err.timeout")
                val value = it.content.toLongOrNull()
                if (value == null || value <= 0) return MyMessageBundle.message("settings.mcp.err.timeout")
            }
            for (key in listOf("environment", "headers")) {
                val obj = config[key] as? JsonObject ?: continue
                if (obj.values.any { v -> v !is JsonPrimitive || !v.isString }) {
                    return MyMessageBundle.message("settings.mcp.err.stringValues", key)
                }
            }
            return null
        }
    }
}
