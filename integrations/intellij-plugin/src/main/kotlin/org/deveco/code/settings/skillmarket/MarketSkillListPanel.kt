package org.deveco.code.settings.skillmarket

import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.UIUtil
import org.deveco.code.MyMessageBundle
import org.deveco.code.skill.market.MarketSkillItem
import org.deveco.code.skill.market.SkillMarketStatus
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.event.ListSelectionEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer

/**
 * Marketplace skill card list: headerless 1-column table of painted 88px cards with
 * bottom-scroll pagination; layout constants follow design doc §5.4.
 */
internal class MarketSkillListPanel(
    private val onAction: (MarketSkillItem) -> Unit,
    private val onSelect: (MarketSkillItem?) -> Unit,
    private val onLoadNextPage: () -> Unit,
    private val onRetry: () -> Unit,
) : JPanel(BorderLayout()) {
    private val model = CardTableModel()
    private val table: JBTable
    private val footer = StatusFooter()

    init {
        table = object : JBTable(model) {
            // getBorder() override rather than set-to-null: the scroll pane re-installs a
            // LaF border on addNotify and that 1px frame is what the design omits.
            override fun getBorder(): javax.swing.border.Border? = null
        }.apply {
            // The card and its slots are design px scaled by JBUI so scaled
            // fonts/icons fit at high DPI.
            rowHeight = com.intellij.util.ui.JBUI.scale(CARD_ROW_HEIGHT)
            autoResizeMode = JTable.AUTO_RESIZE_OFF
            setShowGrid(false)
            intercellSpacing = Dimension(0, 0)
            fillsViewportHeight = true
            setExpandableItemsEnabled(false)
            setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
            tableHeader.isVisible = false
            columnModel.getColumn(0).cellRenderer = CardRenderer()
        }
        // The viewport paints table.background over its full area; matching it to
        // the page background removes the color-step "frame" around the list.
        table.background = UIUtil.getPanelBackground()
        attachSelection()
        attachHover()
        attachIconClicks()
        val scroll = object : JScrollPane(table) {
            // Same getBorder() override as the table: a set-once null does not
            // survive the LAF/addNotify border re-install.
            override fun getBorder(): javax.swing.border.Border? = null
        }.apply {
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBar.unitIncrement = com.intellij.util.ui.JBUI.scale(CARD_ROW_HEIGHT)
        }
        // Cards end flush at the scrollbar: its track lives inside the 262px
        // list width instead of leaving a dead strip to its right.
        val columnWidth = LIST_WIDTH - scroll.verticalScrollBar.preferredSize.width
        table.columnModel.getColumn(0).apply {
            preferredWidth = columnWidth
            minWidth = columnWidth
            maxWidth = columnWidth
        }
        maximumSize = Dimension(LIST_WIDTH, Int.MAX_VALUE)
        attachBottomScroll(scroll)
        add(scroll, BorderLayout.CENTER)
        add(footer, BorderLayout.SOUTH)
    }

    override fun getPreferredSize(): Dimension = Dimension(LIST_WIDTH, super.getPreferredSize().height)

    fun render(items: List<MarketSkillItem>, loadingMore: Boolean, footerMessage: String?) {
        model.items = items
        footer.set(loadingMore, footerMessage)
    }

    /** Empty/loading/error state; `retryable` adds the retry link. */
    fun setEmptyState(message: String?, retryable: Boolean) {
        val text = table.emptyText
        text.clear()
        if (message == null) {
            text.setText(MyMessageBundle.message("skill.market.list.loading"))
        } else {
            text.setText(message)
            if (retryable) {
                text.appendSecondaryText(
                    MyMessageBundle.message("skill.market.retry"),
                    SimpleTextAttributes.LINK_ATTRIBUTES,
                ) {
                    onRetry()
                }
            }
        }
    }

    fun restoreSelection(enName: String?) {
        val index = model.items.indexOfFirst { it.skill.enName == enName }
        if (index >= 0) {
            table.selectionModel.setSelectionInterval(index, index)
        } else {
            // No onSelect(null): a transient clear (render/restore) must not blank
            // the detail; the panel renders the placeholder via recompute's empty branch.
            table.selectionModel.clearSelection()
        }
    }

    private fun attachSelection() {
        table.selectionModel.addListSelectionListener { e: ListSelectionEvent ->
            if (!e.valueIsAdjusting && table.selectedRow >= 0) {
                onSelect(model.items.getOrNull(table.selectedRow))
            }
        }
    }

    private fun attachHover() {
        table.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val row = table.rowAtPoint(e.point)
                val prev = table.getClientProperty("hoveredRow") as? Int ?: -1
                if (row != prev) {
                    table.putClientProperty("hoveredRow", row)
                    table.repaint()
                }
            }
        })
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) {
                table.putClientProperty("hoveredRow", -1)
                table.repaint()
            }
        })
    }

    /** The 24×24 action icon is hit-tested in table coordinates (row offset, design px scaled). */
    private fun attachIconClicks() {
        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val row = table.rowAtPoint(e.point)
                if (row < 0) return
                val item = model.items.getOrNull(row) ?: return
                val rowTop = row * table.rowHeight
                // Same scaled geometry the renderer's status slot is laid out at.
                val iconX =
                    table.width - com.intellij.util.ui.JBUI.scale(ACTION_MARGIN) -
                        com.intellij.util.ui.JBUI.scale(ACTION_SIZE)
                val iconY = rowTop + com.intellij.util.ui.JBUI.scale(ACTION_Y)
                val inIcon = e.point.x in iconX until iconX + com.intellij.util.ui.JBUI.scale(ACTION_SIZE) &&
                    e.point.y in iconY until iconY + com.intellij.util.ui.JBUI.scale(ACTION_SIZE)
                if (inIcon && !item.busy && item.status != SkillMarketStatus.INSTALLED) {
                    onAction(item)
                }
            }
        })
    }

    private fun attachBottomScroll(scroll: JScrollPane) {
        val check = {
            val bar = scroll.verticalScrollBar
            if (bar.maximum - bar.value - bar.visibleAmount <= BOTTOM_TRIGGER) onLoadNextPage()
        }
        scroll.verticalScrollBar.addAdjustmentListener { if (!it.valueIsAdjusting) check() }
        scroll.viewport.addChangeListener { check() }
    }

    private inner class CardTableModel : AbstractTableModel() {
        private var itemsBacking: List<MarketSkillItem> = emptyList()
        private var avatarIndices: IntArray = IntArray(0)

        var items: List<MarketSkillItem>
            get() = itemsBacking
            set(value) {
                val previous = table.selectedRow.takeIf { it >= 0 }?.let { model.items.getOrNull(it)?.skill?.enName }
                itemsBacking = value
                // Card avatar fills follow the list as a whole (vertical
                // neighbours must not wear close families), so they are
                // resolved once per assignment and read per row.
                avatarIndices = avatarColorIndices(value.map { it.skill.name })
                // Suppress the transient clear-then-restore selection events: each
                // clear fired onSelect(null), which reset the detail to the
                // placeholder and back — the detail "flash" on every render pass.
                table.selectionModel.setValueIsAdjusting(true)
                fireTableDataChanged()
                restoreSelection(previous)
                table.selectionModel.setValueIsAdjusting(false)
            }

        /** Palette fill of the card at [row]; the green fallback never renders (row < items.size). */
        fun avatarColor(row: Int): java.awt.Color = AVATAR_PALETTE[avatarIndices.getOrElse(row) { 0 }]

        override fun getRowCount(): Int = items.size
        override fun getColumnCount(): Int = 1
        override fun getColumnName(column: Int): String = ""
        override fun getValueAt(row: Int, col: Int): Any = items[row]
    }

    /** Bottom line under the list: page loading / end-of-list / page error. */
    private class StatusFooter : JComponent() {
        private var loading = false
        private var message: String? = null

        fun set(loading: Boolean, message: String?) {
            this.loading = loading
            this.message = message
            preferredSize = Dimension(LIST_WIDTH, if (loading || message != null) 22 else 4)
            revalidate()
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            val text = when {
                loading -> MyMessageBundle.message("skill.market.list.loading")
                message != null -> message
                else -> return
            }
            val g2 = g as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            // JBFont base so the footer follows DPI scale like every other
            // text (the last self-painted string on this page).
            g2.font = com.intellij.util.ui.JBUI.Fonts.label(11f)
            g2.color = MarketUi.SECONDARY_TEXT
            g2.drawString(text, 4, 14)
        }
    }

    private inner class CardRenderer :
        JPanel(GridBagLayout()),
        TableCellRenderer {
        private val iconLabel = JLabel()

        // The three text rows are fixed scaled 24px slots (design §5.4): 8 top +
        // 24×3 + 8 bottom, all JBUI-scaled so scaled chips fit at high DPI.
        private val nameLabel = object : JBLabel() {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
                height =
                    com.intellij.util.ui.JBUI.scale(ROW_SLOT)
            }
        }
        private val tagPanel = object : JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)) {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
                height =
                    com.intellij.util.ui.JBUI.scale(ROW_SLOT)
            }
        }
        private val downloadLabel = object : JBLabel() {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
                height =
                    com.intellij.util.ui.JBUI.scale(ROW_SLOT)
            }
        }
        private val statusLabel = JLabel()

        private val textPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            nameLabel.alignmentX = java.awt.Component.LEFT_ALIGNMENT
            tagPanel.alignmentX = java.awt.Component.LEFT_ALIGNMENT
            downloadLabel.alignmentX = java.awt.Component.LEFT_ALIGNMENT
            add(nameLabel)
            add(tagPanel)
            add(downloadLabel)
        }

        private var isSelectedRow = false
        private var isHovered = false

        init {
            // Non-opaque: the rounded card shape is painted manually; text lives in
            // real Swing labels so it stays sharp at any scale.
            isOpaque = false
            iconLabel.border = com.intellij.util.ui.JBUI.Borders.empty(2)
            statusLabel.verticalAlignment = javax.swing.SwingConstants.TOP
            nameLabel.font = com.intellij.util.ui.JBUI.Fonts.label(13f)
            downloadLabel.font = com.intellij.util.ui.JBUI.Fonts.label(12f)
            downloadLabel.foreground = UIUtil.getContextHelpForeground()
            tagPanel.isOpaque = false
            val gbc = java.awt.GridBagConstraints()
            // weighty pins the grid to the card top — without it GridBag vertically
            // centers the grid and the icon drifts below its 8px top inset.
            gbc.weighty = 1.0
            gbc.anchor = java.awt.GridBagConstraints.NORTHWEST
            gbc.gridx = 0
            gbc.gridy = 0
            gbc.insets = java.awt.Insets(com.intellij.util.ui.JBUI.scale(ICON_Y), ICON_X, 0, 0)
            add(iconLabel, gbc)
            // weightx=1 pins the text column: icon | 6px | text rows (design §5.4).
            gbc.gridx = 1
            gbc.weightx = 1.0
            gbc.fill = java.awt.GridBagConstraints.HORIZONTAL
            gbc.insets =
                java.awt.Insets(
                    com.intellij.util.ui.JBUI.scale(NAME_Y),
                    com.intellij.util.ui.JBUI.scale(ICON_TEXT_GAP),
                    0,
                    0,
                )
            add(textPanel, gbc)
            gbc.gridx = 2
            gbc.weightx = 0.0
            gbc.fill = java.awt.GridBagConstraints.NONE
            gbc.anchor = java.awt.GridBagConstraints.FIRST_LINE_END
            gbc.insets = java.awt.Insets(
                com.intellij.util.ui.JBUI.scale(ACTION_Y),
                0,
                0,
                com.intellij.util.ui.JBUI.scale(ACTION_MARGIN),
            )
            add(statusLabel, gbc)
        }

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component {
            val current = value as? MarketSkillItem ?: return this
            isSelectedRow = isSelected
            isHovered = row == (table.getClientProperty("hoveredRow") as? Int ?: -1)

            background = when {
                isSelected -> table.selectionBackground
                isHovered -> HOVER_BACKGROUND
                else -> MarketUi.CARD_BACKGROUND
            }

            iconLabel.icon = SkillAvatarIcon(current.skill.name, model.avatarColor(row))
            // The name reserve follows the scaled action slot and text origin
            // so the ellipsis lands where the icon column begins.
            val nameMaxWidth = table.columnModel.getColumn(0).width -
                com.intellij.util.ui.JBUI.scale(ACTION_MARGIN) - com.intellij.util.ui.JBUI.scale(ACTION_SIZE) -
                com.intellij.util.ui.JBUI.scale(NAME_RIGHT_SLACK) - com.intellij.util.ui.JBUI.scale(TEXT_X)
            nameLabel.text = ellipsize(current.skill.name, nameLabel.getFontMetrics(nameLabel.font), nameMaxWidth)
            nameLabel.foreground = if (isSelected) table.selectionForeground else MarketUi.PRIMARY_TEXT

            tagPanel.removeAll()
            // Struts instead of FlowLayout hgap: this runtime adds the hgap
            // before the first chip too, pushing the row off the name's edge.
            current.skill.tags.take(MAX_CHIPS).forEachIndexed { index, tag ->
                if (index > 0) tagPanel.add(Box.createHorizontalStrut(com.intellij.util.ui.JBUI.scale(CHIP_GAP)))
                tagPanel.add(
                    TagChipLabel(tag).apply {
                        foreground = if (isSelected) table.selectionForeground else MarketUi.PRIMARY_TEXT
                    },
                )
            }
            downloadLabel.text = MyMessageBundle.message(
                "skill.market.download.count",
                MarketUi.formatDownload(current.skill.download),
            )
            downloadLabel.foreground = if (isSelected) table.selectionForeground else MarketUi.SECONDARY_TEXT
            // UCD: an installed skill shows nothing at the icon slot; busy
            // keeps the in-flight ring, install/update show their assets.
            statusLabel.icon = if (current.busy || current.status != SkillMarketStatus.INSTALLED) {
                MarketStatusIcon(current.status, current.busy)
            } else {
                null
            }
            return this
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = background
            // UCD: 8px corner RADIUS — RoundRectangle2D takes the full arc
            // diameter, so the arc is 16.
            g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, 16f, 16f))
        }
    }

    companion object {
        private const val LIST_WIDTH = 262
        private const val CARD_ROW_HEIGHT = 88
        private const val ROW_SLOT = 24
        private const val ICON_X = 8
        private const val ICON_Y = 8
        private const val ICON_TEXT_GAP = 6
        private const val TEXT_X = 50
        private const val NAME_Y = 8
        private const val ACTION_SIZE = 24
        private const val ACTION_MARGIN = 8
        private const val ACTION_Y = 8
        private const val CHIP_GAP = 8
        private const val NAME_RIGHT_SLACK = 12
        private const val MAX_CHIPS = 2
        private const val BOTTOM_TRIGGER = 60

        // Dark-aware hover fallback, mirroring the skill page's rowBackground.
        private val HOVER_BACKGROUND = JBColor.namedColor("Table.hoverBackground", JBColor(0xEDF5FC, 0x464A4D))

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
