package org.deveco.code.session.panel

import com.intellij.openapi.ui.popup.JBPopup
import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Rectangle
import java.lang.reflect.Proxy
import java.util.Properties
import javax.swing.JPanel

internal class ChangesRangeContextTest {
    private val screen = Rectangle(0, 0, 1920, 1080)

    private fun branch(name: String, kind: String = "local", current: Boolean = false) = DevEcoHttpApi.VcsBranchInfo(
        name,
        "refs/${if (kind == "remote") "remotes" else "heads"}/$name",
        "0".repeat(40),
        kind,
        current,
    )

    private fun properties(name: String): Map<String, String> =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { "Missing resource $name" }.use { stream ->
            val values = Properties()
            values.load(stream.reader(Charsets.UTF_8))
            values.stringPropertyNames().associateWith(values::getProperty)
        }

    @Test
    fun `range menu keeps its height above the commit pane`() {
        assertEquals(178, changesRangeMenuHeight())
    }

    @Test
    fun `commit submenu opens to the right with room and shares the popup height`() {
        val bounds = pickerPopupBounds(
            anchor = Rectangle(100, 40, 176, 32),
            container = screen,
            menuWidth = 176,
            menuHeight = 178,
            submenuWidth = 281,
            submenuHeight = 336,
        )

        assertEquals(100, bounds.x)
        assertEquals(74, bounds.y)
        assertEquals(457, bounds.width)
        assertEquals(336, bounds.height)
        assertFalse(bounds.submenuOnLeft)
    }

    @Test
    fun `commit submenu flips left when the screen right edge is close`() {
        val bounds = pickerPopupBounds(
            anchor = Rectangle(1700, 40, 176, 32),
            container = screen,
            menuWidth = 176,
            menuHeight = 178,
            submenuWidth = 281,
            submenuHeight = 336,
        )

        assertEquals(1700 - 281, bounds.x)
        assertTrue(bounds.submenuOnLeft)
        assertEquals(457, bounds.width)
    }

    @Test
    fun `narrow docked panel expands across the editor instead of clipping`() {
        // Host docked at the right of a 1920 screen: host-width 360, so the
        // screen in host coordinates runs from -1560 to 360.
        val bounds = pickerPopupBounds(
            anchor = Rectangle(120, 40, 176, 32),
            container = Rectangle(-1560, -40, 1920, 1080),
            menuWidth = 176,
            menuHeight = 178,
            submenuWidth = 281,
            submenuHeight = 336,
        )

        assertEquals(-161, bounds.x)
        assertTrue(bounds.submenuOnLeft)
        assertEquals(457, bounds.width)
        assertEquals(336, bounds.height)
    }

    @Test
    fun `popup flips above the anchor when the bottom is full`() {
        val bounds = pickerPopupBounds(
            anchor = Rectangle(100, 900, 176, 32),
            container = screen,
            menuWidth = 176,
            menuHeight = 178,
            submenuWidth = 281,
            submenuHeight = 336,
        )

        assertEquals(900 - 336 - 2, bounds.y)
    }

    @Test
    fun `popup shrinks to the screen width when the screen is narrower than both panes`() {
        val bounds = pickerPopupBounds(
            anchor = Rectangle(40, 20, 100, 30),
            container = Rectangle(0, 0, 360, 800),
            menuWidth = 176,
            menuHeight = 178,
            submenuWidth = 281,
            submenuHeight = 336,
        )

        assertEquals(0, bounds.x)
        assertEquals(360, bounds.width)
        assertFalse(bounds.submenuOnLeft)
    }

    @Test
    fun `expanded range menu splits into a menu popup and a commit popup 4dp apart`() {
        val combined = pickerPopupBounds(
            anchor = Rectangle(100, 40, 176, 32),
            container = screen,
            menuWidth = 176,
            menuHeight = 178,
            submenuWidth = 280 + 4,
            submenuHeight = 336,
        )
        val rects = splitRangePopupRects(combined, menuWidth = 176, menuHeight = 178, commitHeight = 336, gap = 4)

        assertEquals(Rectangle(100, 74, 176, 178), rects.menu)
        assertEquals(Rectangle(280, 74, 280, 336), rects.commit)
    }

    @Test
    fun `commit popup flips left of the menu while the menu keeps the anchor`() {
        val combined = pickerPopupBounds(
            anchor = Rectangle(1700, 40, 176, 32),
            container = screen,
            menuWidth = 176,
            menuHeight = 178,
            submenuWidth = 280 + 4,
            submenuHeight = 336,
        )
        val rects = splitRangePopupRects(combined, menuWidth = 176, menuHeight = 178, commitHeight = 336, gap = 4)

        assertTrue(combined.submenuOnLeft)
        assertEquals(Rectangle(1700, 74, 176, 178), rects.menu)
        assertEquals(Rectangle(1416, 74, 280, 336), rects.commit)
    }

    @Test
    fun `commit popup fits the width reserved on a narrow screen`() {
        val container = Rectangle(0, 0, 360, 800)
        val combined = pickerPopupBounds(
            anchor = Rectangle(40, 20, 100, 30),
            container = container,
            menuWidth = 176,
            menuHeight = 178,
            submenuWidth = 280 + 4,
            submenuHeight = 336,
        )
        val rects = splitRangePopupRects(combined, menuWidth = 176, menuHeight = 178, commitHeight = 336, gap = 4)

        assertEquals(Rectangle(0, 52, 176, 178), rects.menu)
        assertEquals(Rectangle(180, 52, 180, 336), rects.commit)
        assertTrue(rects.commit.x + rects.commit.width <= container.width)
    }

    @Test
    fun `branch dropdown aligns its right edge to the chip and stays on screen`() {
        val aligned = pickerPopupBounds(
            anchor = Rectangle(1500, 40, 180, 24),
            container = screen,
            menuWidth = 280,
            menuHeight = 320,
            alignEnd = true,
        )
        assertEquals(1400, aligned.x)
        assertEquals(66, aligned.y)
        assertEquals(280, aligned.width)
        assertEquals(320, aligned.height)

        val clamped = pickerPopupBounds(
            anchor = Rectangle(1900, 40, 18, 24),
            container = screen,
            menuWidth = 280,
            menuHeight = 320,
            alignEnd = true,
        )
        assertEquals(1638, clamped.x)
        assertEquals(1640, 1920 - clamped.width)
    }

    @Test
    fun `comparison branch dropdown aligns its left edge to the chip`() {
        val aligned = pickerPopupBounds(
            anchor = Rectangle(1500, 40, 180, 24),
            container = screen,
            menuWidth = 320,
            menuHeight = 320,
            alignEnd = false,
        )

        assertEquals(1500, aligned.x)
        assertEquals(320, aligned.width)
    }

    @Test
    fun `ref labels strip only the full ref namespace`() {
        assertEquals("feature/x", shortRefName("refs/heads/feature/x"))
        assertEquals("origin/develop", shortRefName("refs/remotes/origin/develop"))
        assertEquals("refs/tags/v1", shortRefName("refs/tags/v1"))
    }

    @Test
    fun `branch search matches names and refs case-insensitively`() {
        val branches = listOf(
            branch("develop"),
            branch("feature/Harmony", "remote"),
            branch("release"),
        )

        assertEquals(listOf("feature/Harmony"), filterBranches(branches, "harmony").map { it.name })
        assertEquals(listOf("feature/Harmony"), filterBranches(branches, "remotes").map { it.name })
        assertEquals(branches, filterBranches(branches, "   "))
        assertTrue(filterBranches(branches, "missing").isEmpty())
    }

    @Test
    fun `commit and branch picker resources exist in both bundles`() {
        val english = properties("messages/MyMessageBundle.properties")
        val chinese = properties("messages/MyMessageBundle_zh_CN.properties")
        val required =
            listOf(
                "panel.changes.branch.choose",
                "panel.changes.branch.current",
                "panel.changes.branch.empty",
                "panel.changes.branch.failed",
                "panel.changes.branch.missing",
                "panel.changes.branch.search",
                "panel.changes.branch.truncated",
                "panel.changes.branch.sameCommit",
                "panel.changes.commits.empty",
                "panel.changes.commits.failed",
                "panel.changes.commits.followHead",
                "panel.changes.commits.noSubject",
                "panel.changes.commits.title",
                "panel.changes.vcs.commit",
            )

        for (key in required) {
            assertTrue("Missing English resource $key", key in english)
            assertTrue("Missing Chinese resource $key", key in chinese)
            assertFalse(english.getValue(key).startsWith("!$key!"))
            assertFalse(chinese.getValue(key).startsWith("!$key!"))
        }
        val englishKeys = english.keys.filter {
            it.startsWith("panel.changes.branch.") ||
                it.startsWith("panel.changes.commits.")
        }
        val chineseKeys = chinese.keys.filter {
            it.startsWith("panel.changes.branch.") ||
                it.startsWith("panel.changes.commits.")
        }
        assertEquals(englishKeys.sorted(), chineseKeys.sorted())
    }

    @Test
    fun `popup bounds do not touch popup APIs while the host is not showing`() {
        val popup =
            Proxy.newProxyInstance(
                JBPopup::class.java.classLoader,
                arrayOf(JBPopup::class.java),
            ) { _, method, _ -> throw AssertionError("Unexpected popup call: ${method.name}") } as JBPopup
        val host = JPanel()

        updatePanelPopupBounds(popup, host, Rectangle(0, 0, 200, 100))

        assertFalse(host.isShowing)
    }
}
