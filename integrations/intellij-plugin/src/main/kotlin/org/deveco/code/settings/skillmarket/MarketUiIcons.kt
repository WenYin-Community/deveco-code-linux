package org.deveco.code.settings.skillmarket

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import org.deveco.code.skill.market.SkillMarketStatus
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.text.DecimalFormat
import javax.swing.Icon

/** Painted pieces shared by the market panels: avatar, status icon, download formatting. */
internal object MarketUi {
    /** Link blue, same value as McpStatuses.LINK / the model settings page. */
    val LINK: JBColor = JBColor(Color(0x2476E0), Color(0x5893F5))

    /** Tag-chip fill: UCD DFE1E5 light / 4E5157 dark. */
    val CHIP_BACKGROUND: JBColor = JBColor(Color(0xDFE1E5), Color(0x4E5157))

    /** Action blue for install/update affordances (UCD pending). */
    val ACTION_BLUE: JBColor = JBColor(Color(0x2476E0), Color(0x5893F5))

    /** Primary text (skill names, tag chips, install/update text, selected filter chip): UCD 000000 light / DFE1E6 dark. */
    val PRIMARY_TEXT: JBColor = JBColor(Color(0x000000), Color(0xDFE1E6))

    /** Detail action-button outline: UCD 1px solid, C9CCD6 light / 4E5157 dark. */
    val BUTTON_BORDER: JBColor = JBColor(Color(0xC9CCD6), Color(0x4E5157))

    /** Secondary text (description, download counts, unselected filter chips): UCD 6C707E light / 6F737A dark. */
    val SECONDARY_TEXT: JBColor = JBColor(Color(0x6C707E), Color(0x6F737A))

    /** Delete-button red: UCD DB3B4B light / DB5C5C dark. */
    val DELETE_RED: JBColor = JBColor(Color(0xDB3B4B), Color(0xDB5C5C))

    /** Elevated card fill on the darker page background (the LAF table color). */
    val CARD_BACKGROUND: JBColor = JBColor.namedColor("Table.background", JBColor(Color(0xFFFFFF), Color(0x2B2D30)))

    /** `9,313` below ten thousand, `193.13万` above; the 次下载 suffix comes from the bundle. */
    fun formatDownload(count: Long): String = if (count < 10000) {
        DecimalFormat("#,##0").format(count)
    } else {
        DecimalFormat("0.00万").format(count / 10000.0)
    }
}

/**
 * Avatar palette: six hue families × four shades, index = family * 4 + shade.
 * On a 32px tile the green/teal and amber/orange family pairs read as close,
 * so consecutive cards must never wear either pair (or the same family).
 */
internal val AVATAR_PALETTE: List<Color> = listOf(
    Color(0x89CC8E), Color(0x73BD79), Color(0x5FAD65), Color(0x57965C), // green
    Color(0x548AF7), Color(0x467FF2), Color(0x3574F0), Color(0x366ACF), // blue
    Color(0xF5D273), Color(0xF2C55C), Color(0xD6AE58), Color(0xBA9752), // amber
    Color(0xF0AC81), Color(0xE5986C), Color(0xE08855), Color(0xC77D55), // orange
    Color(0xB589EC), Color(0xA571E6), Color(0x955AE0), Color(0x8150BE), // purple
    Color(0x7DCEC5), Color(0x60C0B5), Color(0x42B1A4), Color(0x24A394), // teal
)

private fun avatarFamiliesTooClose(a: Int, b: Int): Boolean {
    if (a == b) return true
    val pair = if (a < b) a to b else b to a
    return pair == (0 to 5) || pair == (2 to 3)
}

/**
 * Palette index per card, deterministic for a list: the shade follows the
 * name hash while the hue family rotates so vertically adjacent cards never
 * land on families that read as close.
 */
internal fun avatarColorIndices(names: List<String>): IntArray {
    val indices = IntArray(names.size)
    var previousFamily = -1
    for (i in names.indices) {
        val hash = names[i].hashCode()
        var family = Math.floorMod(hash + i, 6)
        while (avatarFamiliesTooClose(family, previousFamily)) {
            family = (family + 1) % 6
        }
        indices[i] = family * 4 + Math.floorMod(hash ushr 8, 4)
        previousFamily = family
    }
    return indices
}

/**
 * 32×32 scaled rounded square with the skill's first character in the more
 * readable of white or dark (radius 4, MCP LetterAvatar rule).
 */
internal class SkillAvatarIcon(name: String, private val color: Color) : Icon {
    private val letter = name.take(1).uppercase().ifEmpty { "?" }
    private val letterColor = readableLetterColor(color)

    override fun getIconWidth(): Int = JBUI.scale(SIZE)

    override fun getIconHeight(): Int = JBUI.scale(SIZE)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val size = JBUI.scale(SIZE)
        g2.color = color
        g2.fillRoundRect(x, y, size, size, JBUI.scale(ARC), JBUI.scale(ARC))
        g2.color = letterColor
        // Scaled label-font base so the glyph follows the UI scale.
        g2.font = JBUI.Fonts.label(LETTER_FONT_SIZE).deriveFont(Font.BOLD)
        val fm = g2.fontMetrics
        g2.drawString(letter, x + (size - fm.stringWidth(letter)) / 2, y + (size + fm.ascent - fm.descent) / 2)
    }

    companion object {
        private const val SIZE = 32
        private const val ARC = 8 // radius 4 -> full arc diameter 8
        private const val LETTER_FONT_SIZE = 15f

        /** WCAG AA normal-text minimum; a 15px bold glyph is not large text. */
        internal const val AA_TEXT_CONTRAST = 4.5

        /**
         * White while it clears AA (4.5:1) — most of the palette is too light
         * for that — then the dark glyph; pure black covers the mid-luminance
         * band where even #212121 misses AA.
         */
        internal fun readableLetterColor(background: Color): Color = when {
            contrastRatio(Color.WHITE, background) >= AA_TEXT_CONTRAST -> Color.WHITE
            contrastRatio(DARK_LETTER, background) >= AA_TEXT_CONTRAST -> DARK_LETTER
            else -> BLACK_LETTER
        }

        /** WCAG relative-luminance contrast ratio between two colors. */
        internal fun contrastRatio(a: Color, b: Color): Double {
            val la = luminance(a)
            val lb = luminance(b)
            return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
        }

        private fun luminance(c: Color): Double {
            fun channel(v: Int): Double {
                val f = v / 255.0
                return if (f <= 0.03928) f / 12.92 else Math.pow((f + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
        }

        private val DARK_LETTER = Color(0x212121)
        private val BLACK_LETTER = Color(0x000000)
    }
}

/** Scaled 24×24 card action icon from the UCD SVG assets; dimmed when installed, ring while busy. */
internal class MarketStatusIcon(private val status: SkillMarketStatus, private val busy: Boolean) : Icon {
    override fun getIconWidth(): Int = JBUI.scale(TILE)

    override fun getIconHeight(): Int = JBUI.scale(TILE)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val tile = JBUI.scale(TILE)
        when {
            busy -> {
                // In-flight marker: a partial ring.
                g2.color = JBColor.namedColor("Label.disabledForeground", 0x999999)
                g2.stroke = java.awt.BasicStroke(
                    JBUI.scale(1.6f),
                    java.awt.BasicStroke.CAP_ROUND,
                    java.awt.BasicStroke.JOIN_ROUND,
                )
                val inset = JBUI.scale(6)
                g2.drawArc(x + inset, y + inset, tile - 2 * inset, tile - 2 * inset, 60, 260)
            }

            status == SkillMarketStatus.UPDATABLE -> UPDATE_ICON.centerIn(c, g2, x, y, tile)

            else -> {
                // Installed: the same download glyph, dimmed to read as disabled.
                if (status == SkillMarketStatus.INSTALLED) {
                    g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, DIMMED_ALPHA)
                }
                INSTALL_ICON.centerIn(c, g2, x, y, tile)
                g2.composite = AlphaComposite.SrcOver
            }
        }
    }

    /** The inner SVG icon scales itself; center it inside the scaled tile. */
    private fun Icon.centerIn(c: Component?, g2: Graphics2D, x: Int, y: Int, tile: Int) {
        paintIcon(c, g2, x + (tile - iconWidth) / 2, y + (tile - iconHeight) / 2)
    }

    companion object {
        // The _dark.svg companions resolve automatically per theme (platform convention).
        private val INSTALL_ICON = com.intellij.openapi.util.IconLoader.getIcon(
            "/icons/skill-market-install.svg",
            MarketStatusIcon::class.java,
        )
        private val UPDATE_ICON = com.intellij.openapi.util.IconLoader.getIcon(
            "/icons/skill-market-update.svg",
            MarketStatusIcon::class.java,
        )
        private const val TILE = 24
        private const val DIMMED_ALPHA = 0.4f
    }
}

/** 1px rounded chip border; insets configurable per UCD spec. */
internal class TagChipBorder(
    private val lineColor: () -> Color,
    private val insets: java.awt.Insets = java.awt.Insets(1, 9, 1, 9),
) : javax.swing.border.AbstractBorder() {
    override fun getBorderInsets(c: Component?): java.awt.Insets =
        java.awt.Insets(insets.top, insets.left, insets.bottom, insets.right)

    override fun paintBorder(c: Component?, g: Graphics, x: Int, y: Int, width: Int, height: Int) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = lineColor()
        g2.draw(java.awt.geom.RoundRectangle2D.Float(x + 0.5f, y + 0.5f, width - 1f, height - 1f, 8f, 8f))
        g2.dispose()
    }
}

/**
 * Tag chip label: the rounded fill is painted in paintComponent UNDER the
 * Swing-render text (a filled paintBorder would cover the glyphs entirely).
 */
internal class TagChipLabel(text: String) : JBLabel(text) {
    init {
        font = JBUI.Fonts.label(13f)
        isOpaque = false
        border = javax.swing.border.EmptyBorder(3, 9, 3, 9)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = MarketUi.CHIP_BACKGROUND
        g2.fill(java.awt.geom.RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, 8f, 8f))
        g2.dispose()
        super.paintComponent(g)
    }
}
