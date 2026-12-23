package org.deveco.code.settings.skillmarket

import com.intellij.util.ui.UIUtil
import org.deveco.code.skill.market.MarketSkill
import org.deveco.code.skill.market.MarketSkillItem
import org.deveco.code.skill.market.SkillMarketStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTable

/**
 * Real-layout tests: the panels are packed into a frame (the test JVM is
 * non-headless) and the visible geometry is asserted — the fixed 331px detail
 * width, left-aligned rows, painted tag chips, and the unified list
 * background (no color-step frame).
 */
class MarketPanelsLayoutTest {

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
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE, busy = false))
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
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `detail tag chips render as swing labels`() {
        val panel = MarketSkillDetailPanel({}, {})
        panel.show(MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE, busy = false))
        val frame = packInCenter(panel, 700, 600)
        try {
            val chips = mutableListOf<TagChipLabel>()
            collect(panel, TagChipLabel::class.java, chips)
            assertEquals(2, chips.size)
            // Every chip keeps its text and fits it inside the rounded fill.
            for (chip in chips) {
                assertTrue("chip text must be preserved", chip.text == "HMOS" || chip.text == "DevEco")
                assertTrue("chip must fit its text", chip.width > 26 && chip.height >= 18)
            }
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `card renderer keeps text column at 6px after the icon and status at right`() {
        val list = MarketSkillListPanel({}, {}, {}, {})
        val frame = packInCenter(list, 700, 600)
        try {
            val table = dive(list, JTable::class.java) as JTable
            val column = table.columnModel.getColumn(0)
            val columnWidth = column.width
            val renderer = column.cellRenderer
                as? javax.swing.table.TableCellRenderer ?: throw AssertionError("card renderer missing")
            // Configure the renderer first (sets the icons/text that drive the
            // column's preferred width), then run the real layout pass.
            renderer.getTableCellRendererComponent(
                table,
                MarketSkillItem(skill(), SkillMarketStatus.INSTALLABLE, busy = false),
                false,
                false,
                0,
                0,
            )
            val card = renderer as? JPanel ?: throw AssertionError("renderer must be a JPanel")
            card.setBounds(0, 0, columnWidth, 88)
            card.doLayout()
            val textPanel = card.components.filterIsInstance<JPanel>().first()
            val iconLabel = card.components.filterIsInstance<JLabel>().first()
            val status = card.components.filterIsInstance<JLabel>().first { it.icon != null }
            val diag = "columnWidth=$columnWidth iconSet=${iconLabel.icon != null} " +
                "iconPref=${iconLabel.preferredSize} text.x=${textPanel.x} text.w=${textPanel.width} " +
                "status.x=${status.x} card.w=${card.width}"
            assertEquals(diag, 50, textPanel.x)
            // Name text, chip fill, and download text share one left edge.
            val nameLabel = textPanel.components.filterIsInstance<JLabel>().first()
            val tagPanel = textPanel.components.filterIsInstance<JPanel>().first()
            val chip = tagPanel.components.filterIsInstance<TagChipLabel>().first()
            assertEquals("chip aligns with the name text", nameLabel.x, chip.x)
            assertEquals("download aligns with the name text", nameLabel.x, downloadProbe(textPanel).x)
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
            // The viewport fills with table.background — it must equal the page
            // background so the boundary cannot read as a frame.
            assertEquals(UIUtil.getPanelBackground(), table.background)
            assertNull(table.border)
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
}
