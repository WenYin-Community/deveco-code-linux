package org.deveco.code.settings

import com.intellij.icons.AllIcons
import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import javax.swing.AbstractAction
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

/**
 * Borderless settings dropdown shared by composer and notification options.
 * The trigger elides long labels while the popup shows their full text.
 */
internal open class SettingsDropdownSelector<T>(
    private val options: List<T>,
    initialValue: T,
    private val optionLabel: (T) -> String,
) : JButton() {
    private companion object {
        const val TRIGGER_HEIGHT = 30
        const val TEXT_LEFT_PADDING = 10
        const val CHEVRON_GAP = 6
        const val CHEVRON_RIGHT_PADDING = 8
        const val POPUP_HORIZONTAL_PADDING = 4
        const val OPTION_ROW_HORIZONTAL_PADDING = 12
        const val CHECKMARK_GAP = 6
        const val MAX_TRIGGER_TEXT_WIDTH = 220
    }

    var value: T = initialValue
        set(newValue) {
            field = newValue
            updatePreferredSize()
            revalidate()
            repaint()
        }

    private val popup = JPopupMenu().apply {
        isOpaque = false
        border = EmptyBorder(0, 0, 0, 0)
    }
    private var hovered = false
    private var rows: List<OptionRow> = emptyList()

    init {
        isOpaque = false
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        font = UIUtil.getLabelFont().deriveFont(Font.BOLD)
        updatePreferredSize()
        addActionListener { togglePopup() }
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                hovered = true
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hovered = false
                repaint()
            }
        })
        popup.addPopupMenuListener(object : PopupMenuListener {
            override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) = repaint()
            override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) = repaint()
            override fun popupMenuCanceled(e: PopupMenuEvent) = repaint()
        })
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = when {
            popup.isVisible -> JBColor(0xF7F8FA, 0x34373C)
            hovered -> JBColor(0xF8F9FB, 0x33363A)
            else -> JBColor(0xFFFFFF, 0x2B2D30)
        }
        g2.fillRoundRect(0, 0, width - 1, height - 1, 8, 8)
        g2.color = JBColor(0xDDE0E4, 0x4A4D52)
        g2.drawRoundRect(0, 0, width - 1, height - 1, 8, 8)

        g2.font = font
        val metrics = g2.fontMetrics
        g2.color = UIUtil.getLabelForeground()
        g2.drawString(
            fittedLabel(optionLabel(value)),
            TEXT_LEFT_PADDING,
            (height - metrics.height) / 2 + metrics.ascent,
        )
        val chevron = if (popup.isVisible) AllIcons.General.ChevronUp else AllIcons.General.ChevronDown
        chevron.paintIcon(
            this,
            g2,
            width - chevron.iconWidth - CHEVRON_RIGHT_PADDING,
            (height - chevron.iconHeight) / 2,
        )
        g2.dispose()
    }

    private fun preferredTriggerWidth(): Int {
        val textWidth = getFontMetrics(font).stringWidth(optionLabel(value))
            .coerceAtMost(MAX_TRIGGER_TEXT_WIDTH)
        val chevronWidth = maxOf(AllIcons.General.ChevronDown.iconWidth, AllIcons.General.ChevronUp.iconWidth)
        return TEXT_LEFT_PADDING + textWidth + CHEVRON_GAP + chevronWidth + CHEVRON_RIGHT_PADDING
    }

    private fun updatePreferredSize() {
        preferredSize = Dimension(preferredTriggerWidth(), TRIGGER_HEIGHT)
        minimumSize = preferredSize
        maximumSize = preferredSize
    }

    private fun preferredPopupWidth(): Int {
        val textWidth = options.maxOf { getFontMetrics(font).stringWidth(optionLabel(it)) }
        return maxOf(
            width,
            POPUP_HORIZONTAL_PADDING * 2 +
                OPTION_ROW_HORIZONTAL_PADDING * 2 +
                textWidth +
                CHECKMARK_GAP +
                CheckmarkIcon.iconWidth,
        )
    }

    private fun fittedLabel(text: String): String {
        val metrics = getFontMetrics(font)
        if (metrics.stringWidth(text) <= MAX_TRIGGER_TEXT_WIDTH) return text
        val ellipsis = "…"
        var end = text.length
        while (end > 0 && metrics.stringWidth(text.take(end) + ellipsis) > MAX_TRIGGER_TEXT_WIDTH) end--
        return text.take(end) + ellipsis
    }

    private fun togglePopup() {
        if (popup.isVisible) {
            popup.isVisible = false
            return
        }
        popup.removeAll()
        val content = RoundedPopupPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = EmptyBorder(4, POPUP_HORIZONTAL_PADDING, 4, POPUP_HORIZONTAL_PADDING)
        }
        rows = options.map { option ->
            OptionRow(option).also { row ->
                content.add(row)
                if (option != options.last()) content.add(Box.createVerticalStrut(2))
            }
        }
        val popupWidth = preferredPopupWidth()
        content.preferredSize = Dimension(popupWidth, content.preferredSize.height)
        popup.add(content)
        popup.show(this, width - popupWidth, height + 4)
        SwingUtilities.invokeLater {
            rows.firstOrNull { it.option == value }?.requestFocusInWindow()
        }
    }

    private inner class OptionRow(val option: T) : JPanel(BorderLayout()) {
        private var rowHovered = false

        init {
            isOpaque = false
            isFocusable = true
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            border = EmptyBorder(0, OPTION_ROW_HORIZONTAL_PADDING, 0, OPTION_ROW_HORIZONTAL_PADDING)
            preferredSize = Dimension(0, 32)
            minimumSize = preferredSize
            maximumSize = Dimension(Int.MAX_VALUE, 32)
            add(
                JLabel(optionLabel(option)).apply {
                    font = UIUtil.getLabelFont()
                },
                BorderLayout.CENTER,
            )
            if (option == value) {
                add(
                    JLabel(CheckmarkIcon).apply {
                        border = EmptyBorder(0, CHECKMARK_GAP, 0, 0)
                    },
                    BorderLayout.EAST,
                )
            }
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    rowHovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    rowHovered = false
                    repaint()
                }

                override fun mouseClicked(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON1) choose()
                }
            })
            addFocusListener(object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = repaint()
                override fun focusLost(e: FocusEvent) = repaint()
            })
            inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "choose")
            inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "choose")
            actionMap.put(
                "choose",
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = choose()
                },
            )
        }

        override fun paintComponent(g: Graphics) {
            val fill = when {
                option == value -> JBColor(0xF0F1F3, 0x393C41)
                rowHovered || hasFocus() -> JBColor(0xF7F8FA, 0x34373C)
                else -> null
            }
            if (fill != null) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = fill
                g2.fillRoundRect(0, 0, width - 1, height - 1, 6, 6)
                g2.dispose()
            }
            super.paintComponent(g)
        }

        private fun choose() {
            value = option
            popup.isVisible = false
            this@SettingsDropdownSelector.requestFocusInWindow()
        }
    }
}

private class RoundedPopupPanel : JPanel() {
    init {
        isOpaque = false
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = JBColor(0xFFFFFF, 0x2B2D30)
        g2.fillRoundRect(0, 0, width - 1, height - 1, 8, 8)
        g2.color = JBColor(0xDDE0E4, 0x4A4D52)
        g2.drawRoundRect(0, 0, width - 1, height - 1, 8, 8)
        g2.dispose()
        super.paintComponent(g)
    }
}

private object CheckmarkIcon : Icon {
    override fun getIconWidth(): Int = 14

    override fun getIconHeight(): Int = 14

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = UIUtil.getLabelForeground()
        g2.stroke = BasicStroke(1.7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val path = Path2D.Float().apply {
            moveTo(x + 2.5, y + 7.5)
            lineTo(x + 5.5, y + 10.5)
            lineTo(x + 11.5, y + 3.5)
        }
        g2.draw(path)
        g2.dispose()
    }
}
