package org.deveco.code.settings.skillmarket

import com.intellij.util.ui.UIUtil
import org.deveco.code.MyMessageBundle
import org.deveco.code.skill.market.MarketBusyOp
import org.deveco.code.skill.market.MarketSkill
import org.deveco.code.skill.market.MarketSkillItem
import org.deveco.code.skill.market.SkillMarketStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import java.awt.GraphicsEnvironment
import java.awt.font.TextAttribute
import javax.swing.JButton
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.UIManager

/**
 * Real-layout tests: the panels are packed into a frame and the visible
 * geometry asserted (331px detail, chips, background). Packing needs a
 * display peer, so the suite skips on headless JVMs (CI runners); run it
 * locally for the geometry assertions.
 */
class MarketPanelsLayoutTest {

    @Before
    fun requireDisplay() {
        assumeFalse("real-layout assertions need a display peer", GraphicsEnvironment.isHeadless())
    }

    private fun skill(): MarketSkill = MarketSkill(
        id = "id-1",
        enName = "test-skill",
        name = "test-skill",
        description = "Retrieve grounded ArkTS references for pure non-UI ArkTS work and ArkTS API usage.",
        latestVersion = "1.0.0",
        download = 19313,
        tags = listOf("HMOS", "DevEco"),
    )

    /** Packs [component] into the CENTER of a [width]×[height] frame (peer created, not shown). */
    private fun packInCenter(component: java.awt.Component, width: Int, height: Int): JFrame {
        val frame = JFrame()
        frame.layout = java.awt.BorderLayout()
        frame.add(component, java.awt.BorderLayout.CENTER)
        frame.setSize(width, height)
        frame.pack()
        return frame
    }

    private fun dive(
        component: java.awt.Component,
        type: Class<*>,
        predicate: (java.awt.Component) -> Boolean = {
            true
        },
    ): java.awt.Component? = when {
        type.isInstance(component) && predicate(component) -> component
        component is java.awt.Container -> component.components.firstNotNullOfOrNull { dive(it, type, predicate) }
        else -> null
    }

    private fun <T : java.awt.Component> collect(component: java.awt.Component, type: Class<T>, into: MutableList<T>) {
        if (type.isInstance(component)) into.add(type.cast(component))
        if (component is java.awt.Container) component.components.forEach { collect(it, type, into) }
    }

    @Test
    fun `detail keeps fixed width, full-width divider and 12px text inset`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE))
        val frame = packInCenter(panel, 700, 600)
        try {
            assertEquals(331, panel.width)
            // The divider spans the full 331px with zero side spacing.
            val divider = dive(panel, JPanel::class.java) { it.height == 1 && it.width == 331 }
                ?: throw AssertionError("full-width divider missing")
            assertEquals(0, divider.x)
            // Text rows keep the 12px side inset (name label + its border).
            val name = dive(panel, javax.swing.JLabel::class.java) as? javax.swing.JLabel
                ?: throw AssertionError("name label missing")
            assertEquals(12, name.x + (name.border?.getBorderInsets(name)?.left ?: 0))
            // The name is the scaled 16px label font, semi-bold (600): AWT has no
            // style constant between PLAIN and BOLD, so the weight lives in the
            // TextAttribute map.
            assertEquals(com.intellij.util.ui.JBUI.Fonts.label(16f).size2D, name.font.size2D)
            assertEquals(TextAttribute.WEIGHT_SEMIBOLD, name.font.attributes[TextAttribute.WEIGHT])
            // Framed rows align with the name text (no FlowLayout leading gap).
            val button = dive(panel, javax.swing.JButton::class.java) as? javax.swing.JButton
                ?: throw AssertionError("action button missing")
            assertEquals(12, button.x)
            val chip = dive(panel, TagChipLabel::class.java) as? TagChipLabel
                ?: throw AssertionError("tag chip missing")
            assertEquals(12, chip.x)
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `detail tag chips render as swing labels`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE))
        val frame = packInCenter(panel, 700, 600)
        try {
            val chips = mutableListOf<TagChipLabel>()
            collect(panel, TagChipLabel::class.java, chips)
            assertEquals(2, chips.size)
            // Every chip keeps its text and fits it inside the rounded fill.
            for (chip in chips) {
                assertTrue("chip text must be preserved", chip.text == "HMOS" || chip.text == "DevEco")
                assertTrue("chip must fit its text", chip.width > 26 && chip.height >= 18)
                assertEquals(
                    "chip font is the scaled 13f label font",
                    com.intellij.util.ui.JBUI.Fonts.label(13f).size2D,
                    chip.font.size2D,
                )
            }
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `card renderer keeps text column at 6px after the icon and status at right`() {
        // The bootstrap LaF's bold Label.font would mask the not-bold assertion below.
        val originalLabelFont = UIManager.getFont("Label.font")
        if (originalLabelFont != null) {
            UIManager.put("Label.font", originalLabelFont.deriveFont(java.awt.Font.PLAIN))
        }
        val list = try {
            MarketSkillListPanel({}, {}, {}, {})
        } finally {
            if (originalLabelFont != null) {
                UIManager.put("Label.font", originalLabelFont)
            }
        }
        val frame = packInCenter(list, 700, 600)
        try {
            val table = dive(list, JTable::class.java) as JTable
            val column = table.columnModel.getColumn(0)
            val columnWidth = column.width
            val renderer = column.cellRenderer
                as? javax.swing.table.TableCellRenderer ?: throw AssertionError("card renderer missing")
            // Configure the renderer first, then run the real layout pass.
            renderer.getTableCellRendererComponent(
                table,
                MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE),
                false,
                false,
                0,
                0,
            )
            val card = renderer as? JPanel ?: throw AssertionError("renderer must be a JPanel")
            card.setBounds(0, 0, columnWidth, com.intellij.util.ui.JBUI.scale(88))
            card.doLayout()
            val textPanel = card.components.filterIsInstance<JPanel>().first()
            // Run the inner layouts so the rows and chips get their real geometry.
            textPanel.doLayout()
            textPanel.components.filterIsInstance<JPanel>()
                .forEach { it.doLayout() }
            val iconLabel = card.components.filterIsInstance<JLabel>().first()
            val status = card.components.filterIsInstance<JLabel>().first { it.icon != null }
            val diag = "columnWidth=$columnWidth iconSet=${iconLabel.icon != null} " +
                "iconPref=${iconLabel.preferredSize} text.x=${textPanel.x} text.w=${textPanel.width} " +
                "status.x=${status.x} card.w=${card.width}"
            assertEquals(diag, 50, textPanel.x)
            // The chip bounds must be laid out (width > 0) or the equality is vacuous 0 == 0.
            val nameLabel = textPanel.components.filterIsInstance<JLabel>().first()
            val tagPanel = textPanel.components.filterIsInstance<JPanel>().first()
            val chip = tagPanel.components.filterIsInstance<TagChipLabel>().first()
            assertTrue("chip must be laid out", chip.width > 0)
            assertEquals("chip aligns with the name text", nameLabel.x, chip.x)
            assertEquals("download aligns with the name text", nameLabel.x, downloadProbe(textPanel).x)
            // The card name is the plain scaled 13f label font: no bold derivation on top.
            assertEquals(com.intellij.util.ui.JBUI.Fonts.label(13f).size2D, nameLabel.font.size2D)
            assertFalse("card name must be regular weight", nameLabel.font.isBold)
            // Chips are 13f and the download count 12f, both scaled label fonts (§5.4).
            assertEquals("chip font", com.intellij.util.ui.JBUI.Fonts.label(13f).size2D, chip.font.size2D)
            assertEquals(
                "download font",
                com.intellij.util.ui.JBUI.Fonts.label(12f).size2D,
                downloadProbe(textPanel).font.size2D,
            )
            // Fixed scaled 24px slots: 8 top + 24×3 rows leaves the 8px bottom margin (§5.4).
            val slot = com.intellij.util.ui.JBUI.scale(24)
            assertEquals("name slot height", slot, nameLabel.height)
            assertEquals("tag slot height", slot, tagPanel.height)
            assertEquals("download slot height", slot, downloadProbe(textPanel).height)
            assertEquals(
                "text column bottom margin",
                com.intellij.util.ui.JBUI.scale(8),
                card.height - (textPanel.y + textPanel.height),
            )
        } finally {
            frame.dispose()
        }
    }

    private fun downloadProbe(textPanel: java.awt.Container): java.awt.Component =
        textPanel.components.filterIsInstance<JLabel>().last()

    @Test
    fun `list background matches the page so no frame shows`() {
        val list = MarketSkillListPanel({}, {}, {}, {})
        val frame = packInCenter(list, 700, 600)
        try {
            val table = dive(list, JTable::class.java) as JTable
            assertEquals(UIUtil.getPanelBackground(), table.background)
            // packInCenter DISPLAYED the panel (addNotify ran): the LAF re-installs a 1px border
            // exactly there; both must stay structurally null (getBorder override).
            assertNull(table.border)
            val scroll = dive(list, JScrollPane::class.java) as JScrollPane
            assertNull("scroll pane border re-installed on display", scroll.border)
            // The card fill is the elevated real table color instead.
            assertNotEquals(table.background, MarketUi.CARD_BACKGROUND)
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `detail placeholder shows when nothing is selected`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.showNoSelection()
        val frame = packInCenter(panel, 700, 600)
        try {
            assertTrue(panel.components.isNotEmpty())
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `detail placeholder is centered across the 331px panel`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.showNoSelection()
        val frame = packInCenter(panel, 700, 600)
        try {
            assertEquals(331, panel.width)
            val placeholder = dive(panel, JLabel::class.java) as? JLabel ?: throw AssertionError("placeholder missing")
            assertEquals(javax.swing.SwingConstants.CENTER, placeholder.horizontalAlignment)
            // The label must fill the panel width, or centering is a no-op on a shrunk panel.
            assertEquals(0, placeholder.x)
            assertEquals(331, placeholder.width)
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `detail more link keeps the 12px side inset`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE))
        val frame = packInCenter(panel, 700, 600)
        try {
            val link = dive(panel, JLabel::class.java) {
                (it as? JLabel)?.text == MyMessageBundle.message("skill.market.detail.more")
            } as? JLabel ?: throw AssertionError("more link missing")
            val left = link.border?.getBorderInsets(link)?.left ?: 0
            assertEquals(12, link.x + left)
            // The ↗ arrow is the theme-paired external-link icon, right of the text.
            assertNotNull("more link must carry the external-link icon", link.icon)
            assertEquals(
                "icon must sit right of the text",
                javax.swing.SwingConstants.LEFT,
                link.horizontalTextPosition,
            )
            // The link sits 8px under the last description line (height follows the content).
            val area = dive(panel, javax.swing.JTextArea::class.java) as? javax.swing.JTextArea
                ?: throw AssertionError("description area missing")
            val wrapper = area.parent
            assertEquals(8, link.y - (wrapper.y + wrapper.height))
            assertTrue("short description must shrink below the 10-line cap", wrapper.height < 100)
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `description height re-measures after the column width changes`() {
        val longText = (1..12).joinToString(" ") { "grounded ArkTS reference chunk number $it" }
        val item = MarketSkillItem(skill().copy(description = longText), SkillMarketStatus.INSTALLABLE)
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(item)
        val frame = packInCenter(panel, 700, 600)
        try {
            val area = dive(panel, javax.swing.JTextArea::class.java) as? javax.swing.JTextArea
                ?: throw AssertionError("description area missing")
            val wrapper = area.parent
            val narrow = wrapper.height
            assertTrue("long text must wrap to several lines (h=$narrow)", narrow > 40)
            // Widen the frame: the wrapped height must shrink (the preferredSize cache froze it once).
            repeat(3) {
                javax.swing.SwingUtilities.invokeAndWait {
                    frame.setSize(1100, 600)
                    frame.validate()
                }
            }
            assertTrue(
                "wider column must shrink the description (was $narrow, now ${wrapper.height})",
                wrapper.height < narrow,
            )
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `detail vertical gaps stay 12 and 8 in a tall column`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE))
        val frame = packInCenter(panel, 700, 600)
        try {
            // The leftover height must go to the trailing glue, never stretch the rows.
            javax.swing.SwingUtilities.invokeAndWait {
                frame.setSize(700, 600)
                frame.validate()
            }
            assertTrue("column must be taller than the content", panel.height > 400)
            val buttonRow = dive(panel, JPanel::class.java) { row ->
                (row as? java.awt.Container)?.components?.any { it is JButton } == true
            } ?: throw AssertionError("button row missing")
            val tagRow = dive(panel, JPanel::class.java) { row ->
                (row as? java.awt.Container)?.components?.any { it is TagChipLabel } == true
            } ?: throw AssertionError("tag row missing")
            val divider = dive(panel, JPanel::class.java) { it.height == 1 }
                ?: throw AssertionError("divider missing")
            val download = dive(panel, JLabel::class.java) { (it as? JLabel)?.text?.contains("1.93万") == true }
                ?: throw AssertionError("download label missing")
            assertEquals(
                "download count is the scaled 12f label font",
                com.intellij.util.ui.JBUI.Fonts.label(12f).size2D,
                download.font.size2D,
            )
            assertEquals("button row stays at the 28px button height", 28, buttonRow.height)
            assertEquals("tag row stays at its preferred height", tagRow.preferredSize.height, tagRow.height)
            assertEquals("button row to divider gap", 12, divider.y - (buttonRow.y + buttonRow.height))
            assertEquals("tag row to download gap", 8, download.y - (tagRow.y + tagRow.height))
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `detail preferred width stays at the 331px minimum after stretching`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE))
        val frame = packInCenter(panel, 700, 600)
        try {
            // Widen the column: the preferred width must stay pinned at the 331px minimum.
            repeat(3) {
                javax.swing.SwingUtilities.invokeAndWait {
                    frame.setSize(1000, 600)
                    frame.validate()
                }
            }
            assertTrue("column must have stretched", panel.width >= 900)
            assertEquals(331, panel.preferredSize.width)
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `settings-style scroll pane adapts when the window narrows again`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE))
        // The IDE Settings dialog hosts the component in a scroll pane; a non-Scrollable
        // client clamps to max(viewport, preferred), so narrowing re-flows only if the
        // preferred width never grew with the window.
        val scroll = JScrollPane(panel)
        val frame = JFrame()
        frame.layout = java.awt.BorderLayout()
        frame.add(scroll, java.awt.BorderLayout.CENTER)
        frame.pack()
        try {
            repeat(3) {
                javax.swing.SwingUtilities.invokeAndWait {
                    frame.setSize(1000, 600)
                    frame.validate()
                }
            }
            val widened = panel.width
            assertTrue("column must have stretched with the window", widened >= 900)
            repeat(3) {
                javax.swing.SwingUtilities.invokeAndWait {
                    frame.setSize(760, 600)
                    frame.validate()
                }
            }
            assertTrue(
                "column must shrink back with the window",
                panel.width < widened - 100,
            )
            val bar = scroll.horizontalScrollBar
            assertEquals(
                "no horizontal scrollbar may be needed above the 614px minimum",
                bar.maximum,
                bar.visibleAmount,
            )
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `a long detail name never widens the scrollable panel`() {
        // A name wider than the window: the re-ellipsized label text must not
        // feed back into the preferred width (the old ratchet kept the widened
        // size and left a horizontal scrollbar behind after narrowing).
        val longName = "very-long-skill-name-".repeat(6)
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill().copy(name = longName), SkillMarketStatus.INSTALLABLE))
        val scroll = JScrollPane(panel)
        val frame = JFrame()
        frame.layout = java.awt.BorderLayout()
        frame.add(scroll, java.awt.BorderLayout.CENTER)
        frame.pack()
        try {
            repeat(3) {
                javax.swing.SwingUtilities.invokeAndWait {
                    frame.setSize(1000, 600)
                    frame.validate()
                }
            }
            val widened = panel.width
            assertTrue("column must have stretched with the window", widened >= 900)
            repeat(3) {
                javax.swing.SwingUtilities.invokeAndWait {
                    frame.setSize(760, 600)
                    frame.validate()
                }
            }
            assertEquals("preferred width stays pinned at the 331px minimum", 331, panel.preferredSize.width)
            assertTrue(
                "column must shrink back with the window (was $widened, now ${panel.width})",
                panel.width < widened - 100,
            )
            val bar = scroll.horizontalScrollBar
            assertEquals("no horizontal scrollbar may be needed", bar.maximum, bar.visibleAmount)
            // The label re-ellipsized to the narrowed width; no stale full text.
            val name = dive(panel, JLabel::class.java) as? JLabel ?: throw AssertionError("name label missing")
            assertTrue(
                "name text must fit the narrowed column",
                name.getFontMetrics(name.font).stringWidth(name.text) <= panel.width - 24,
            )
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `a long name re-shown into a wide column uses the column width`() {
        // show() rebuilds the rows without resizing the column: the name must
        // re-ellipsize immediately, not stay at the 331px initial clip.
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE))
        val frame = packInCenter(panel, 700, 600)
        try {
            repeat(3) {
                javax.swing.SwingUtilities.invokeAndWait {
                    frame.setSize(1000, 600)
                    frame.validate()
                }
            }
            assertTrue("column must be wide now", panel.width >= 900)
            // A different skill (the detail signature keys on id/enName, not name).
            val longName = "long-skill-name-".repeat(8)
            panel.show(
                MarketSkillItem(
                    skill().copy(id = "id-long", enName = longName, name = longName),
                    SkillMarketStatus.INSTALLABLE,
                ),
            )
            val name = dive(panel, JLabel::class.java) as? JLabel ?: throw AssertionError("name label missing")
            assertTrue(
                "re-shown name must use the current column width (text width ${name.getFontMetrics(
                    name.font,
                ).stringWidth(name.text)})",
                name.getFontMetrics(name.font).stringWidth(name.text) > 331,
            )
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `search field editor fills the 186x34 box for a 28px visible outline`() {
        // V2.2: the box is pinned to 186x34 and the editor fills it; the Darcula border
        // insets its outline 3px per side, so the VISIBLE outline is 180x28.
        val field = com.intellij.ui.SearchTextField(false).apply {
            preferredSize = java.awt.Dimension(186, 34)
            maximumSize = java.awt.Dimension(186, 34)
            textEditor.preferredSize = java.awt.Dimension(186, 34)
            textEditor.maximumSize = java.awt.Dimension(186, 34)
        }
        val frame = packInCenter(field, 700, 600)
        try {
            assertEquals(186, field.width)
            assertEquals(34, field.height)
            val editor = field.textEditor
            assertEquals("editor x", 0, editor.x)
            assertEquals("editor y", 0, editor.y)
            assertEquals("editor fills the box width", 186, editor.width)
            assertEquals("editor fills the box height", 34, editor.height)
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `busy detail shows a single button labeled for the running operation`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.UPDATABLE, MarketBusyOp.UPDATE))
        val frame = packInCenter(panel, 700, 600)
        try {
            val buttons = mutableListOf<JButton>()
            collect(panel, JButton::class.java, buttons)
            assertEquals("an update in flight shows ONE busy button", 1, buttons.size)
            assertEquals("Updating...", buttons[0].text)
            assertFalse("the busy button is disabled", buttons[0].isEnabled)

            // Switching the running op to DELETE must relabel, never add a second button.
            panel.show(MarketSkillItem(skill(), SkillMarketStatus.UPDATABLE, MarketBusyOp.DELETE))
            val after = mutableListOf<JButton>()
            collect(panel, JButton::class.java, after)
            assertEquals(1, after.size)
            assertEquals("Deleting...", after[0].text)
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `same-name skills with different ids refresh the detail`() {
        val panel = MarketSkillDetailPanel({}, {})
        val first =
            MarketSkillItem(skill().copy(id = "id-a", description = "first description"), SkillMarketStatus.INSTALLABLE)
        val second =
            MarketSkillItem(
                skill().copy(id = "id-b", description = "second description"),
                SkillMarketStatus.INSTALLABLE,
            )
        panel.show(first)
        val frame = packInCenter(panel, 700, 600)
        try {
            panel.show(second)
            val area = dive(panel, javax.swing.JTextArea::class.java) as? javax.swing.JTextArea
                ?: throw AssertionError("description area missing")
            assertEquals("second description", area.text)
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `detail description uses the platform label font`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE))
        val frame = packInCenter(panel, 700, 600)
        try {
            val area = dive(panel, javax.swing.JTextArea::class.java) as? javax.swing.JTextArea
                ?: throw AssertionError("description area missing")
            // A plain JTextArea would inherit the monospace TextArea.font; it must match the pages.
            assertEquals(UIUtil.getLabelFont().family, area.font.family)
        } finally {
            frame.dispose()
        }
    }
}
