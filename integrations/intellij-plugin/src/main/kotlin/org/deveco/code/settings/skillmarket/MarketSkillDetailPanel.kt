package org.deveco.code.settings.skillmarket

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.UIUtil
import org.deveco.code.MyMessageBundle
import org.deveco.code.skill.market.MarketSkillItem
import org.deveco.code.skill.market.SkillMarketConfig
import org.deveco.code.skill.market.SkillMarketStatus
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.FontMetrics
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextArea

/**
 * Skill detail: name, state-dependent button row, tags, download count, clipped
 * description, "More details" link (design §5.5); signature-guarded re-renders.
 */
internal class MarketSkillDetailPanel(
    private val onInstall: (MarketSkillItem) -> Unit,
    private val onDelete: (MarketSkillItem) -> Unit,
) : JPanel(BorderLayout()) {
    private val log = com.intellij.openapi.diagnostic.Logger.getInstance(MarketSkillDetailPanel::class.java)
    private var signature: String? = null
    private val placeholder = JBLabel(MyMessageBundle.message("skill.market.detail.placeholder")).apply {
        foreground = UIUtil.getContextHelpForeground()
    }

    private val content = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        // No horizontal insets here: the divider spans the full 331px width
        // (0px side spacing) and text rows carry their own 12px side insets.
        border = BorderFactory.createEmptyBorder(8, 0, 12, 0)
    }

    init {
        add(placeholder, BorderLayout.CENTER)
        isOpaque = false
        // Cap the width: BoxLayout would otherwise stretch the panel beyond
        // 331px and push left-aligned content toward the middle.
        maximumSize = Dimension(DETAIL_WIDTH, Int.MAX_VALUE)
        minimumSize = Dimension(DETAIL_WIDTH, 0)
    }

    fun showNoSelection() {
        signature = null
        content.removeAll()
        add(placeholder, BorderLayout.CENTER)
        revalidate()
        repaint()
    }

    fun show(item: MarketSkillItem) {
        val nextSignature = "${item.skill.enName}|${item.status}|${item.busy}"
        if (nextSignature == signature) return
        signature = nextSignature
        remove(placeholder)
        content.removeAll()
        // One failing row must not blank the whole panel — log and keep the rest.
        runCatching { buildContent(item) }.onFailure {
            log.warn("Skill detail render failed for '${item.skill.enName}'", it)
        }
        add(content, BorderLayout.CENTER)
        revalidate()
        repaint()
    }

    private fun buildContent(item: MarketSkillItem) {
        addToContent(nameLabel(item.skill.name))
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
    }

    /** Y-BoxLayout centers children by default — pin every row to the left edge. */
    private fun addToContent(c: java.awt.Component) {
        (c as? JComponent)?.alignmentX = java.awt.Component.LEFT_ALIGNMENT
        content.add(c)
    }

    private fun nameLabel(name: String): JComponent = JBLabel(name).apply {
        font = font.deriveFont(Font.BOLD, 13f)
        horizontalAlignment = javax.swing.SwingConstants.LEFT
        border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
        toolTipText = name
    }

    private fun buttonRow(item: MarketSkillItem): JComponent = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
        isOpaque = false
        border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
        when (item.status) {
            SkillMarketStatus.INSTALLABLE -> add(
                actionButton("skill.market.state.install", MarketUi.ACTION_BLUE, item) {
                    onInstall(item)
                },
            )

            SkillMarketStatus.UPDATABLE -> {
                add(actionButton("skill.market.state.update", MarketUi.ACTION_BLUE, item) { onInstall(item) })
                add(actionButton("skill.market.state.delete", MarketUi.DELETE_RED, item) { onDelete(item) })
            }

            SkillMarketStatus.INSTALLED -> add(
                actionButton("skill.market.state.delete", MarketUi.DELETE_RED, item) {
                    onDelete(item)
                },
            )
        }
    }

    /** 72×28 outline button: 1px rounded border in the action color. */
    private fun actionButton(key: String, borderColor: JBColor, item: MarketSkillItem, action: () -> Unit): JButton {
        val busy = item.busy
        val textKey = when {
            !busy -> key
            key == "skill.market.state.install" -> "skill.market.state.installing"
            key == "skill.market.state.update" -> "skill.market.state.updating"
            else -> "skill.market.state.deleting"
        }
        return JButton(MyMessageBundle.message(textKey)).apply {
            isOpaque = false
            isFocusPainted = false
            margin = java.awt.Insets(0, 0, 0, 0)
            horizontalAlignment = javax.swing.SwingConstants.LEFT
            horizontalTextPosition = javax.swing.SwingConstants.LEFT
            foreground = if (busy) JBColor.namedColor("Label.disabledForeground", 0x999999) else borderColor
            border = TagChipBorder(
                { if (busy) JBColor.border() else borderColor },
                java.awt.Insets(1, 9, 1, 9),
            )
            preferredSize = Dimension(BUTTON_WIDTH, BUTTON_HEIGHT)
            maximumSize = Dimension(BUTTON_WIDTH, BUTTON_HEIGHT)
            isEnabled = !busy
            if (!busy) addActionListener { action() }
            toolTipText = "${item.skill.enName} ${MyMessageBundle.message(textKey)}"
        }
    }

    private fun divider(): JComponent = JPanel().apply {
        isOpaque = true
        background = JBColor.border()
        // Full panel width, zero side spacing (design §3.4.3).
        maximumSize = Dimension(DETAIL_WIDTH, 1)
        preferredSize = Dimension(DETAIL_WIDTH, 1)
    }

    private fun tagRow(tags: List<String>): JComponent = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
        isOpaque = false
        alignmentX = java.awt.Component.LEFT_ALIGNMENT
        border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
        for (tag in tags) {
            add(TagChipLabel(tag).apply { foreground = MarketUi.CHIP_FOREGROUND })
        }
    }

    private fun downloadLabel(count: Long): JComponent = JBLabel(
        MyMessageBundle.message("skill.market.download.count", MarketUi.formatDownload(count)),
    ).apply {
        font = font.deriveFont(Font.PLAIN, 11f)
        horizontalAlignment = javax.swing.SwingConstants.LEFT
        border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
        foreground = UIUtil.getContextHelpForeground()
    }

    /**
     * Natural Swing wrapping — no pre-cut text; the preferred height is capped
     * at 10 wrapped lines so anything past the cap is simply clipped (design
     * §3.4.6). The full text stays in the tooltip and behind "More details".
     */
    private fun description(text: String): JComponent {
        val area = JTextArea(text).apply {
            lineWrap = true
            wrapStyleWord = true
            isEditable = false
            isOpaque = false
            font = font.deriveFont(Font.PLAIN, 12f)
        }
        val lineHeight = area.getFontMetrics(area.font).height
        // Deterministic preferred size: an unset wrapping JTextArea reports the
        // full unwrapped width, which sends the BoxLayout split into shrink chaos.
        area.preferredSize = Dimension(DETAIL_WIDTH - 24, DESCRIPTION_MAX_LINES * lineHeight + 2)
        area.toolTipText = text
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
            add(area, BorderLayout.CENTER)
        }
    }

    private fun moreLink(item: MarketSkillItem): java.awt.Component {
        val url = SkillMarketConfig.detailPageUrl(item.skill.id)
        if (url == null) return Box.createVerticalGlue()
        val label = JBLabel(MyMessageBundle.message("skill.market.detail.more") + " ↗").apply {
            foreground = MarketUi.LINK
            horizontalAlignment = javax.swing.SwingConstants.LEFT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            font = font.deriveFont(Font.PLAIN, 12f)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    com.intellij.ide.BrowserUtil.browse(url)
                }
            })
        }
        return label
    }

    companion object {
        private const val DETAIL_WIDTH = 331
        private const val BUTTON_WIDTH = 72
        private const val BUTTON_HEIGHT = 28
        private const val DESCRIPTION_MAX_LINES = 10
    }
}
