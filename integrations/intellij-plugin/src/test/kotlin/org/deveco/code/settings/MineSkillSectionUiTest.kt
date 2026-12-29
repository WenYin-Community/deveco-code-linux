package org.deveco.code.settings

import com.intellij.openapi.project.Project
import com.intellij.util.ui.JBUI
import org.deveco.code.skill.SkillEntry
import org.deveco.code.skill.SkillType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.lang.reflect.Proxy
import javax.swing.JButton
import javax.swing.JTable

/**
 * Construction-time regressions for the "Mine" section: the icon buttons
 * must carry accessible names, stay keyboard-focusable and start with the
 * delete disabled; the row height follows the scaled 24px design constant.
 * All assertions are LaF-independent (no display needed).
 */
class MineSkillSectionUiTest {

    @Test
    fun `icon buttons carry accessible names, keyboard focus and a disabled delete`() {
        val section = MineSkillSection(stubProject(), ::emptyRows, {}, SkillType.GLOBAL)
        val allButtons = mutableListOf<JButton>()
        collect(section.component, JButton::class.java, allButtons)
        // Scrollbar arrow buttons are JButtons too; the icon pair is the
        // tooltip-bearing toolbar buttons.
        val iconButtons = allButtons.filter { it.toolTipText != null }
        assertEquals("the toolbar has an import and a delete button", 2, iconButtons.size)
        for (button in iconButtons) {
            assertTrue("icon button must stay keyboard-focusable", button.isFocusable)
            assertEquals(
                "accessible name must mirror the tooltip",
                button.toolTipText,
                button.getAccessibleContext().accessibleName,
            )
            // Preferred sizes come back as plain Dimensions; compare per axis.
            assertEquals("26x26 design px, JBUI-scaled (width)", JBUI.size(26).width, button.preferredSize.width)
            assertEquals("26x26 design px, JBUI-scaled (height)", JBUI.size(26).height, button.preferredSize.height)
        }
        // Deletion needs a loaded selection: the delete button starts disabled.
        assertEquals(1, iconButtons.count { !it.isEnabled })
        assertEquals("the import button is enabled from the start", 1, iconButtons.count { it.isEnabled })
    }

    @Test
    fun `skill rows are the scaled 24px design height`() {
        val section = MineSkillSection(stubProject(), ::emptyRows, {}, SkillType.GLOBAL)
        val tables = mutableListOf<JTable>()
        collect(section.component, JTable::class.java, tables)
        assertEquals(1, tables.size)
        assertEquals("row height is the scaled 24px design constant", JBUI.scale(24), tables[0].rowHeight)
    }

    /** Construction touches no Project methods; a do-nothing proxy is enough. */
    private fun stubProject(): Project = Proxy.newProxyInstance(
        Project::class.java.classLoader,
        arrayOf(Project::class.java),
    ) { _, _, _ -> null } as Project

    private fun emptyRows(): MutableList<SkillEntry> = mutableListOf()

    private fun <T : Component> collect(component: Component, type: Class<T>, into: MutableList<T>) {
        if (type.isInstance(component)) into.add(type.cast(component))
        if (component is Container) {
            component.components.forEach { collect(it, type, into) }
        }
    }
}
