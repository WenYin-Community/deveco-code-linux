package org.deveco.code.settings.skillmarket

import org.deveco.code.skill.market.MarketSkill
import org.deveco.code.skill.market.MarketTagFilter
import org.deveco.code.skill.market.PendingMeta
import org.deveco.code.skill.market.SkillMarketSettings
import org.deveco.code.skill.market.SkillMarketStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for the market tab's companion functions (no UI): the
 * empty-state verdict, footer rule, auto-update candidate and built-in filter.
 */
class MarketTabPanelLogicTest {

    private fun skill(id: String = "id-1", enName: String = "test-skill"): MarketSkill = MarketSkill(
        id = id,
        enName = enName,
        name = enName,
        description = "description",
        latestVersion = "1.0.0",
        download = 19313,
        tags = listOf("HMOS", "DevEco"),
    )

    @Test
    fun `empty state waits for the catalog chain to settle`() {
        // Null = keep "loading": the empty verdict only renders once the chain settles.
        assertNull(MarketTabPanel.emptyStateMessageKey(MarketTagFilter.UPDATABLE, chainLoading = true))
        assertNull(MarketTabPanel.emptyStateMessageKey(MarketTagFilter.HMOS, chainLoading = true))
        assertNull(MarketTabPanel.emptyStateMessageKey(MarketTagFilter.DEVECO, chainLoading = true))
        assertEquals(
            "skill.market.list.updatableEmpty",
            MarketTabPanel.emptyStateMessageKey(MarketTagFilter.UPDATABLE, chainLoading = false),
        )
        assertEquals(
            "skill.market.list.empty",
            MarketTabPanel.emptyStateMessageKey(MarketTagFilter.ALL, chainLoading = false),
        )
        assertEquals(
            "skill.market.list.empty",
            MarketTabPanel.emptyStateMessageKey(MarketTagFilter.DEVECO, chainLoading = false),
        )
    }

    @Test
    fun `append footer shows only for user-scrolled loads under existing cards`() {
        // §5.9/§6.2.4: the footer belongs to a user scroll; the prefetch stays silent.
        assertTrue(MarketTabPanel.footerLoadingVisible(userTriggered = true, itemsEmpty = false))
        assertFalse(MarketTabPanel.footerLoadingVisible(userTriggered = true, itemsEmpty = true))
        assertFalse(MarketTabPanel.footerLoadingVisible(userTriggered = false, itemsEmpty = false))
        assertFalse(MarketTabPanel.footerLoadingVisible(userTriggered = false, itemsEmpty = true))
    }

    @Test
    fun `auto update candidate skips tried, builtin and non-updatable skills`() {
        val a = skill("a", "alpha")
        val b = skill("b", "beta")
        val updatable = { s: MarketSkill ->
            if (s.enName == "beta") SkillMarketStatus.UPDATABLE else SkillMarketStatus.INSTALLABLE
        }
        // alpha comes first in order but is not updatable — the candidate is beta.
        assertEquals(
            "beta",
            MarketTabPanel.autoUpdateCandidate(listOf(a, b), updatable, emptySet(), { false })?.enName,
        )
        // A tried skill is not retried until the next catalog load.
        assertNull(MarketTabPanel.autoUpdateCandidate(listOf(a, b), updatable, setOf("beta"), { false }))
        // Built-ins are skipped even when updatable.
        assertNull(MarketTabPanel.autoUpdateCandidate(listOf(b), updatable, emptySet(), { it == "beta" }))
    }

    private fun pending(enName: String): PendingMeta = PendingMeta(
        enName = enName,
        version = "2.0.0",
        sha256 = "sha",
        size = 1L,
        skillsRoot = "/tmp/skills",
        downloadedAt = "2026-12-24T00:00:00+08:00",
    )

    @Test
    fun `auto consume picks the first pending not yet attempted`() {
        val a = pending("alpha")
        val b = pending("beta")
        assertEquals("alpha", MarketTabPanel.nextPendingToAutoConsume(listOf(a, b), emptySet())?.enName)
    }

    @Test
    fun `auto consume skips an attempted pending and moves to the next`() {
        val a = pending("alpha")
        val b = pending("beta")
        // alpha's install failed and kept the package: the next selection is beta,
        // never alpha again within the same catalog load.
        assertEquals("beta", MarketTabPanel.nextPendingToAutoConsume(listOf(a, b), setOf("alpha"))?.enName)
    }

    @Test
    fun `auto consume yields null once every pending was attempted`() {
        val a = pending("alpha")
        val b = pending("beta")
        assertNull(MarketTabPanel.nextPendingToAutoConsume(listOf(a, b), setOf("alpha", "beta")))
        assertNull(MarketTabPanel.nextPendingToAutoConsume(emptyList(), emptySet()))
    }

    @Test
    fun `builtin skills are filtered from every view`() {
        // Both built-in categories (defaults/BUILTIN and harness/bundled) must vanish from every view.
        val plain = skill("a", "alpha")
        val updatable = skill("b", "beta")
        val builtin = skill("c", "gamma")
        val bundled = skill("d", "customize-deveco")
        val catalog = listOf(plain, updatable, builtin, bundled)
        val status = { s: MarketSkill ->
            if (s.enName == "beta") SkillMarketStatus.UPDATABLE else SkillMarketStatus.INSTALLABLE
        }
        val isBuiltin = { name: String -> name == "gamma" || name == "customize-deveco" }
        for (view in MarketTagFilter.values()) {
            val visible = MarketTabPanel.visibleMarketSkills(catalog, view, status, isBuiltin).map { it.enName }
            assertFalse("view $view must not render a built-in", visible.contains("gamma"))
            assertFalse("view $view must not render a bundled skill", visible.contains("customize-deveco"))
        }
        // The updatable filter still applies within the survivors.
        assertEquals(
            listOf("beta"),
            MarketTabPanel.visibleMarketSkills(catalog, MarketTagFilter.UPDATABLE, status, isBuiltin).map { it.enName },
        )
        // An empty deny-list (backend down) keeps the cards visible — the op guard is the net.
        assertEquals(
            catalog.size,
            MarketTabPanel.visibleMarketSkills(catalog, MarketTagFilter.ALL, status) { false }.size,
        )
    }

    @Test
    fun `settings service is registered in the plugin descriptor, defaults on`() {
        // The market tab constructor reads this service: an unregistered lookup blanks the tab.
        val pluginXml = javaClass.classLoader.getResourceAsStream("META-INF/plugin.xml")!!
            .bufferedReader().readText()
        assertTrue(
            "SkillMarketSettings must stay registered as an applicationService",
            pluginXml.contains("org.deveco.code.skill.market.SkillMarketSettings"),
        )
        assertTrue("auto-update must default to on", SkillMarketSettings.MyState().autoUpdate)
    }

    @Test
    fun `avatar palette rotates families without close neighbours`() {
        val names = listOf("alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa")
        val indices = avatarColorIndices(names)
        assertEquals(names.size, indices.size)
        assertTrue("indices must stay inside the 24-color palette", indices.all { it in AVATAR_PALETTE.indices })
        assertEquals("same list must resolve the same indices", indices.toList(), avatarColorIndices(names).toList())
        assertNoCloseAvatarNeighbours(indices)
        // Reordering re-runs the family chain: the reversed list is neighbour-safe too.
        assertNoCloseAvatarNeighbours(avatarColorIndices(names.reversed()))
    }

    @Test
    fun `avatar palette handles empty, single, filtered and negative-hash names`() {
        assertTrue(avatarColorIndices(emptyList()).isEmpty())

        val single = avatarColorIndices(listOf("solo"))
        assertEquals(1, single.size)
        assertTrue(single[0] in AVATAR_PALETTE.indices)

        // A filtered subset stays inside the palette and neighbour-safe.
        val subset = avatarColorIndices(listOf("alpha", "gamma", "epsilon", "eta"))
        assertTrue(subset.all { it in AVATAR_PALETTE.indices })
        assertNoCloseAvatarNeighbours(subset)

        // A name hashing negative must resolve like any other.
        val negativeHash = (0..999).map { "probe$it" }.first { it.hashCode() < 0 }
        val probed = avatarColorIndices(listOf(negativeHash, "next"))
        assertTrue(probed.all { it in AVATAR_PALETTE.indices })
        assertNoCloseAvatarNeighbours(probed)
    }

    @Test
    fun `avatar letters clear AA contrast on every palette fill`() {
        // A 15px bold glyph is not WCAG large text: every fill needs 4.5:1.
        for (fill in AVATAR_PALETTE) {
            val letter = SkillAvatarIcon.readableLetterColor(fill)
            assertTrue(
                "letter $letter on $fill must clear AA (${SkillAvatarIcon.contrastRatio(letter, fill)})",
                SkillAvatarIcon.contrastRatio(letter, fill) >= SkillAvatarIcon.AA_TEXT_CONTRAST,
            )
        }
        // The ladder picks per color: the darkest blue keeps white, the light
        // amber goes dark, and the mid band where #212121 misses goes black.
        assertEquals(java.awt.Color.WHITE, SkillAvatarIcon.readableLetterColor(java.awt.Color(0x366ACF)))
        assertEquals(java.awt.Color(0x212121), SkillAvatarIcon.readableLetterColor(java.awt.Color(0xF5D273)))
        assertEquals(java.awt.Color.BLACK, SkillAvatarIcon.readableLetterColor(java.awt.Color(0x3574F0)))
    }

    /** Families that read as close on a 32px tile: same family, green/teal, amber/orange. */
    private fun assertNoCloseAvatarNeighbours(indices: IntArray) {
        for (i in 1 until indices.size) {
            val a = indices[i - 1] / 4
            val b = indices[i] / 4
            val pair = if (a < b) a to b else b to a
            assertTrue(
                "adjacent cards must not wear close families ($a then $b)",
                a != b && pair != (0 to 5) && pair != (2 to 3),
            )
        }
    }
}
