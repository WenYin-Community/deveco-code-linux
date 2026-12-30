package org.deveco.code.skill.market

import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.settings.skillmarket.MarketSkillDetailPanel
import org.deveco.code.settings.skillmarket.MarketUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests: download formatting, detail URL, three-state derivation. */
class SkillMarketLogicTest {

    // --- MarketUi.formatDownload ---

    @Test
    fun `formats below ten thousand with thousand separators`() {
        assertEquals("0", MarketUi.formatDownload(0))
        assertEquals("9,313", MarketUi.formatDownload(9313))
        assertEquals("9,999", MarketUi.formatDownload(9999))
    }

    @Test
    fun `formats ten thousand and above in wan with two decimals`() {
        assertEquals("1.00万", MarketUi.formatDownload(10000))
        assertEquals("1.93万", MarketUi.formatDownload(19313))
        assertEquals("193.13万", MarketUi.formatDownload(1931300))
    }

    // --- SkillMarketConfig.detailPageUrl ---

    @Test
    fun `detail page url embeds the marketplace skill id`() {
        assertEquals(
            "https://matrix.openharmony.cn/#/skillSquare/details?id=6a15c4343a79e364c8d3b6f8",
            SkillMarketConfig.detailPageUrl("6a15c4343a79e364c8d3b6f8"),
        )
    }

    @Test
    fun `blank skill id hides the more-details link`() {
        assertNull(SkillMarketConfig.detailPageUrl(""))
        assertNull(SkillMarketConfig.detailPageUrl(" "))
    }

    // --- SkillMarketManager.statusOf (three-state derivation) ---

    private fun service(): SkillMarketStateService = SkillMarketStateService()

    @Test
    fun `unregistered skill is installable`() {
        val service = service()
        try {
            SkillMarketManager.stateServiceForTest = service
            assertEquals(SkillMarketStatus.INSTALLABLE, SkillMarketManager.statusOf("never-installed", "1.0.0"))
        } finally {
            SkillMarketManager.stateServiceForTest = null
        }
    }

    @Test
    fun `registered skill at the latest version is installed`() {
        val service = service()
        try {
            SkillMarketManager.stateServiceForTest = service
            service.record("same-ver", "1.2.0", "aa")
            assertEquals(SkillMarketStatus.INSTALLED, SkillMarketManager.statusOf("same-ver", "1.2.0"))
        } finally {
            SkillMarketManager.stateServiceForTest = null
        }
    }

    @Test
    fun `registered skill behind the latest version is updatable`() {
        val service = service()
        try {
            SkillMarketManager.stateServiceForTest = service
            service.record("old-ver", "1.0.0", "aa")
            assertEquals(SkillMarketStatus.UPDATABLE, SkillMarketManager.statusOf("old-ver", "2.0.0"))
        } finally {
            SkillMarketManager.stateServiceForTest = null
        }
    }

    @Test
    fun `missing version on either side never reports an update`() {
        val service = service()
        try {
            SkillMarketManager.stateServiceForTest = service
            // Marketplace without version info.
            service.record("no-market-ver", "1.0.0", "aa")
            assertEquals(SkillMarketStatus.INSTALLED, SkillMarketManager.statusOf("no-market-ver", null))
            assertEquals(SkillMarketStatus.INSTALLED, SkillMarketManager.statusOf("no-market-ver", ""))
            // Installed before the marketplace carried versions.
            service.record("no-local-ver", "", "aa")
            assertEquals(SkillMarketStatus.INSTALLED, SkillMarketManager.statusOf("no-local-ver", "3.0.0"))
        } finally {
            SkillMarketManager.stateServiceForTest = null
        }
    }

    // --- builtin deny-list (deveco-cli parity: built-ins are CLI-managed) ---

    @Test
    fun `builtin-named marketplace skills are denied install and delete`() {
        SkillMarketManager.builtinNamesForTest = setOf("deveco-cli")
        try {
            val blocked = SkillMarketManager.builtinGuard("deveco-cli")
            assertEquals(SkillOpError.BUILTIN_CONFLICT, blocked!!.kind)
            assertNull(SkillMarketManager.builtinGuard("other-skill"))
            assertTrue(SkillMarketManager.isBuiltinSkill("deveco-cli"))
            assertTrue(!SkillMarketManager.isBuiltinSkill("other-skill"))
        } finally {
            SkillMarketManager.builtinNamesForTest = null
        }
    }

    @Test
    fun `empty deny-list is refetched after a successful reconnect`() {
        SkillMarketManager.builtinNamesForTest = null
        // Simulates the reconnect path: the snapshot was taken while the
        // backend was down (empty deny-list); the entries fetch now succeeds.
        SkillMarketManager.skillEntriesForTest = {
            listOf(DevEcoHttpApi.SkillEntry("deveco-cli", "", "", DevEcoHttpApi.SkillScope.BUILTIN, enabled = true))
        }
        try {
            val blocked = SkillMarketManager.builtinGuardAfterReconnect(null, "deveco-cli")
            assertEquals(SkillOpError.BUILTIN_CONFLICT, blocked!!.kind)
            assertTrue(SkillMarketManager.isBuiltinSkill("deveco-cli"))
        } finally {
            SkillMarketManager.skillEntriesForTest = null
        }
    }

    @Test
    fun `a failed entries fetch keeps the last deny-list snapshot`() {
        SkillMarketManager.builtinNamesForTest = null
        SkillMarketManager.skillEntriesForTest = {
            listOf(DevEcoHttpApi.SkillEntry("deveco-cli", "", "", DevEcoHttpApi.SkillScope.BUILTIN, enabled = true))
        }
        try {
            SkillMarketManager.refreshBuiltinNames(null)
            // The backend goes down again: the fetch fails, the snapshot survives.
            SkillMarketManager.skillEntriesForTest = { throw java.io.IOException("backend down") }
            SkillMarketManager.refreshBuiltinNames(null)
            assertTrue(SkillMarketManager.isBuiltinSkill("deveco-cli"))
        } finally {
            SkillMarketManager.skillEntriesForTest = null
        }
    }
}
