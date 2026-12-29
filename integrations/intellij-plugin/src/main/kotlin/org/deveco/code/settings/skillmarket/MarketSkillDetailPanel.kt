package org.deveco.code.settings.skillmarket

import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import org.deveco.code.MyMessageBundle
import org.deveco.code.skill.market.MarketBusyOp
import org.deveco.code.skill.market.MarketSkillItem
import org.deveco.code.skill.market.SkillMarketConfig
import org.deveco.code.skill.market.SkillMarketStatus
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.font.TextAttribute
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextArea

/**
 * Skill detail: name, state-dependent button row, tags, download count, clipped
 * description, "More details" link (design 5.5); signature-guarded re-renders.
 */
internal class MarketSkillDetailPanel(
    private val onInstall: (MarketSkillItem) -> Unit,
    private val onDelete: (MarketSkillItem) -> Unit,
) : JPanel(BorderLayout()) {
    private val log = com.intellij.openapi.diagnostic.Logger.getInstance(MarketSkillDetailPanel::class.java)
    private var signature: String? = null
    private var nameEllipsizeAdapter: java.awt.event.ComponentAdapter? = null
    private val placeholder = JBLabel(MyMessageBundle.message("skill.market.detail.placeholder")).apply {
        foreground = MarketUi.SECONDARY_TEXT
        // JBLabel inherits LEADING; design 5.5 centers the placeholder, and the
        // preferred width must fill the 331px panel or centering is a no-op.
        horizontalAlignment = javax.swing.SwingConstants.CENTER
        verticalAlignment = javax.swing.SwingConstants.CENTER
        preferredSize = Dimension(DETAIL_WIDTH, getPreferredSize().height)
    }

    private val content = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        // No horizontal insets here: rows carry their own 12px side insets
        // (the divider spans the full width, design 3.4.3).
        border = BorderFactory.createEmptyBorder(8, 0, 12, 0)
    }

    init {
        add(placeholder, BorderLayout.CENTER)
        isOpaque = false
        // The detail column is flexible: it grows with the window (down to its
        // 331px minimum) so the divider and description follow the page width.
        maximumSize = Dimension(Int.MAX_VALUE, Int.MAX_VALUE)
        minimumSize = Dimension(DETAIL_WIDTH, 0)
    }

    /**
     * Preferred width pinned to the 331px minimum: a re-ellipsized name may be
     * wider than that, and feeding it into the preferred width makes a
     * scroll-pane host keep the widened size after the window narrows again.
     */
    override fun getPreferredSize(): Dimension = Dimension(DETAIL_WIDTH, super.getPreferredSize().height)

    fun showNoSelection() {
        signature = null
        detachNameReEllipsize()
        content.removeAll()
        add(placeholder, BorderLayout.CENTER)
        revalidate()
        repaint()
    }

    fun show(item: MarketSkillItem) {
        // The id is part of the signature: two market skills may share an
        // enName (different ids) and the detail must follow the selection.
        val nextSignature = "${item.skill.id}|${item.skill.enName}|${item.status}|${item.busyOp}"
        if (nextSignature == signature) return
        signature = nextSignature
        remove(placeholder)
        content.removeAll()
        // One failing row must not blank the whole panel: log and keep the rest.
        runCatching { buildContent(item) }.onFailure {
            log.warn("Skill detail render failed for '${item.skill.enName}'", it)
        }
        add(content, BorderLayout.CENTER)
        revalidate()
        repaint()
    }

    private fun buildContent(item: MarketSkillItem) {
        val name = nameLabel(item.skill.name)
        addToContent(name)
        addToContent(Box.createVerticalStrut(8))
        addToContent(buttonRow(item))
        addToContent(Box.createVerticalStrut(12))
        addToContent(divider())
        addToContent(Box.createVerticalStrut(12))
        addToContent(tagRow(item.skill.tags))
        addToContent(Box.createVerticalStrut(8))
        addToContent(downloadLabel(item.skill.download))
        addToContent(Box.createVerticalStrut(8))
        addToContent(description(item.skill.description))
        addToContent(Box.createVerticalStrut(8))
        addToContent(moreLink(item))
        content.add(Box.createVerticalGlue())
        attachNameReEllipsize(name, item.skill.name)
    }

    /** Y-BoxLayout centers children by default; pin every row to the left edge. */
    private fun addToContent(c: java.awt.Component) {
        (c as? JComponent)?.alignmentX = java.awt.Component.LEFT_ALIGNMENT
        content.add(c)
    }

    /** The flexible column re-ellipsizes the name against its runtime width. */
    private fun attachNameReEllipsize(label: JComponent, name: String) {
        detachNameReEllipsize()
        val adapter = object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) {
                (label as? JBLabel)?.let { ellipsizeName(it, name) }
            }
        }
        nameEllipsizeAdapter = adapter
        content.addComponentListener(adapter)
        // A re-show into an already-laid-out column never fires componentResized:
        // apply the current width once, or the name stays at the 331px clip.
        if (content.width > 0) (label as? JBLabel)?.let { ellipsizeName(it, name) }
    }

    private fun detachNameReEllipsize() {
        nameEllipsizeAdapter?.let(content::removeComponentListener)
        nameEllipsizeAdapter = null
    }

    private fun ellipsizeName(label: JBLabel, name: String) {
        label.text = ellipsize(name, label.getFontMetrics(label.font), content.width - 24)
    }

    private fun nameLabel(name: String): JComponent = JBLabel(name).apply {
        // 16px semi-bold (600): AWT style bits stop at PLAIN/BOLD, so the
        // intermediate weight is set through the attribute map; the size comes
        // from the scaled label font so the hierarchy survives high-DPI.
        font = com.intellij.util.ui.JBUI.Fonts.label(16f).deriveFont(
            mapOf(TextAttribute.WEIGHT to TextAttribute.WEIGHT_SEMIBOLD),
        )
        foreground = MarketUi.PRIMARY_TEXT
        horizontalAlignment = javax.swing.SwingConstants.LEFT
        border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
        toolTipText = name
        text = ellipsize(name, getFontMetrics(font), DETAIL_WIDTH - 24)
    }

    private fun buttonRow(item: MarketSkillItem): JComponent = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
        isOpaque = false
        border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
        // Struts instead of FlowLayout hgap: this runtime adds the hgap before
        // the first component too, pushing the button off the 12px text edge.
        if (item.busy) {
            // A single in-flight button labeled for the RUNNING operation: an
            // update must never read as "Deleting..." next to it (design 5.7).
            val key = if (item.busyOp == MarketBusyOp.DELETE) "skill.market.state.delete" else "skill.market.state.update"
            add(actionButton(key, item, null))
        } else when (item.status) {
            SkillMarketStatus.INSTALLABLE -> add(actionButton("skill.market.state.install", item, { onInstall(item) }))

            SkillMarketStatus.UPDATABLE -> {
                add(actionButton("skill.market.state.update", item, { onInstall(item) }))
                add(Box.createHorizontalStrut(BUTTON_GAP))
                add(actionButton("skill.market.state.delete", item, { onDelete(item) }))
            }

            SkillMarketStatus.INSTALLED -> add(
                actionButton("skill.market.state.delete", item, { onDelete(item) }),
            )
        }
        // Pin the row height: an unpinned FlowLayout row is stretchable and the
        // 12px strut below the buttons would grow with the window.
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    /** 72x28 outline button: 1px neutral border with centered text; delete keeps the red pair. */
    private fun actionButton(key: String, item: MarketSkillItem, action: (() -> Unit)?): JButton {
        val busy = item.busy
        val isDelete = key == "skill.market.state.delete"
        // While an op is in flight the label follows the RUNNING operation —
        // an update in flight never labels the delete button "Deleting...".
        val textKey = when {
            busy -> when (item.busyOp) {
                MarketBusyOp.INSTALL -> "skill.market.state.installing"
                MarketBusyOp.UPDATE -> "skill.market.state.updating"
                MarketBusyOp.DELETE -> "skill.market.state.deleting"
                null -> key
            }
            else -> key
        }
        return JButton(MyMessageBundle.message(textKey)).apply {
            isOpaque = false
            isFocusPainted = false
            margin = java.awt.Insets(0, 0, 0, 0)
            horizontalAlignment = javax.swing.SwingConstants.CENTER
            horizontalTextPosition = javax.swing.SwingConstants.CENTER
            foreground = when {
                busy -> JBColor.namedColor("Label.disabledForeground", 0x999999)
                isDelete -> MarketUi.DELETE_RED
                else -> MarketUi.PRIMARY_TEXT
            }
            border = TagChipBorder(
                {
                    when {
                        busy -> JBColor.border()
                        isDelete -> MarketUi.DELETE_RED
                        else -> MarketUi.BUTTON_BORDER
                    }
                },
                java.awt.Insets(1, 9, 1, 9),
            )
            preferredSize = Dimension(BUTTON_WIDTH, BUTTON_HEIGHT)
            maximumSize = Dimension(BUTTON_WIDTH, BUTTON_HEIGHT)
            isEnabled = !busy
            if (!busy) action?.let { addActionListener { it() } }
            toolTipText = "${item.skill.enName} ${MyMessageBundle.message(textKey)}"
        }
    }

    private fun divider(): JComponent = JPanel().apply {
        isOpaque = true
        background = JBColor.border()
        // Stretches with the flexible panel width (design 3.4.3).
        maximumSize = Dimension(Int.MAX_VALUE, 1)
        preferredSize = Dimension(DETAIL_WIDTH, 1)
    }

    private fun tagRow(tags: List<String>): JComponent = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
        isOpaque = false
        alignmentX = java.awt.Component.LEFT_ALIGNMENT
        border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
        // Struts instead of FlowLayout hgap: this runtime adds the hgap before
        // the first chip too, pushing the row off the 12px text edge.
        tags.forEachIndexed { index, tag ->
            if (index > 0) add(Box.createHorizontalStrut(TAG_GAP))
            add(TagChipLabel(tag).apply { foreground = MarketUi.PRIMARY_TEXT })
        }
        // Same height pin as the button row: an unpinned row stretches and the
        // 8px gap to the download count below grows with the window.
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private fun downloadLabel(count: Long): JComponent = JBLabel(
        MyMessageBundle.message("skill.market.download.count", MarketUi.formatDownload(count)),
    ).apply {
        font = com.intellij.util.ui.JBUI.Fonts.label(12f)
        horizontalAlignment = javax.swing.SwingConstants.LEFT
        border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
        foreground = MarketUi.SECONDARY_TEXT
    }

    /**
     * Natural Swing wrapping; the height follows the wrapped line count capped
     * at 10 lines (design 3.4.6), with the full text in the tooltip.
     */
    private fun description(text: String): JComponent {
        // updateUI re-applies our font after the LAF installs its own (the
        // height was computed against the render font — no void under it).
        val area = object : JTextArea(text) {
            override fun updateUI() {
                super.updateUI()
                font = com.intellij.util.ui.JBUI.Fonts.label(12f)
                foreground = MarketUi.SECONDARY_TEXT
            }
        }.apply {
            lineWrap = true
            wrapStyleWord = true
            isEditable = false
            isOpaque = false
            foreground = MarketUi.SECONDARY_TEXT
            font = com.intellij.util.ui.JBUI.Fonts.label(12f)
        }
        // Deterministic preferred size: height measured BY SWING at the real
        // wrap width (setSize first), never predicted from font metrics.
        measureDescription(area, DESCRIPTION_PREF_WIDTH)
        area.toolTipText = text
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
            add(area, BorderLayout.CENTER)
            // Cap the height at the measured value (unbounded max makes
            // BoxLayout stretch this row — the void under the description).
            maximumSize = Dimension(Int.MAX_VALUE, area.preferredSize.height)
            // Re-measure on resize so the text re-wraps at the new width.
            attachReMeasure(this, area)
        }
    }

    /** Re-wraps [area] at the panel's runtime width and re-caps the row height. */
    private fun attachReMeasure(row: JPanel, area: JTextArea) {
        row.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) {
                val wrapWidth = row.width - 24
                if (wrapWidth <= 0) return
                val previous = area.preferredSize
                val target = measureDescription(area, wrapWidth)
                row.maximumSize = Dimension(Int.MAX_VALUE, target.height)
                if (previous != target) {
                    row.revalidate()
                    row.repaint()
                }
            }
        })
    }

    /**
     * Swing-measured wrapped height at [width], capped at the 10-line clip;
     * the pinned preferred WIDTH stays the 331px constant, never [width].
     */
    private fun measureDescription(area: JTextArea, width: Int): Dimension {
        // setPreferredSize pins the component cache: clear it so each
        // measurement re-runs at the new width, then re-pin the capped result.
        area.preferredSize = null
        area.setSize(width, 100_000)
        val natural = area.preferredSize.height
        val lineHeight = area.getFontMetrics(area.font).height
        val target = Dimension(DESCRIPTION_PREF_WIDTH, natural.coerceAtMost(DESCRIPTION_MAX_LINES * lineHeight + 2))
        area.preferredSize = target
        return target
    }

    private fun moreLink(item: MarketSkillItem): java.awt.Component {
        val url = SkillMarketConfig.detailPageUrl(item.skill.id)
        if (url == null) return Box.createVerticalGlue()
        // The external-link arrow is the theme-paired UCD SVG asset (_dark.svg
        // companion resolves per theme).
        val label = JBLabel(MyMessageBundle.message("skill.market.detail.more")).apply {
            foreground = MarketUi.LINK
            horizontalAlignment = javax.swing.SwingConstants.LEFT
            // LEFT text position places the icon after the text: "More details ↗".
            horizontalTextPosition = javax.swing.SwingConstants.LEFT
            icon = DETAIL_LINK_ICON
            iconTextGap = 2
            // Same 12px side insets as every other detail row (design 5.5).
            border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            font = com.intellij.util.ui.JBUI.Fonts.label(12f)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    com.intellij.ide.BrowserUtil.browse(url)
                }
            })
        }
        return label
    }

    companion object {
        // The _dark.svg companion resolves automatically per theme (platform convention).
        private val DETAIL_LINK_ICON = IconLoader.getIcon(
            "/icons/skill-market-detail-link.svg",
            MarketSkillDetailPanel::class.java,
        )
        private const val DETAIL_WIDTH = 331
        private const val DESCRIPTION_PREF_WIDTH = DETAIL_WIDTH - 24
        private const val BUTTON_WIDTH = 72
        private const val BUTTON_HEIGHT = 28
        private const val BUTTON_GAP = 8
        private const val TAG_GAP = 8
        private const val DESCRIPTION_MAX_LINES = 10

        private fun ellipsize(text: String, fm: java.awt.FontMetrics, maxWidth: Int): String {
            if (fm.stringWidth(text) <= maxWidth) return text
            var candidate = text
            while (candidate.isNotEmpty() && fm.stringWidth("$candidate…") > maxWidth) {
                candidate = candidate.dropLast(1)
            }
            return "$candidate…"
        }
    }
}
