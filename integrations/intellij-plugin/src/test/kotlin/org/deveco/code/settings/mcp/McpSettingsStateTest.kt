package org.deveco.code.settings.mcp

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain unit tests for [McpSettingsState]: the detail snapshot recomputes
 * file-truth and drops staged intents/caches of servers that disappeared,
 * staging renders through buildRows, serverChanges skips no-op intents, and
 * markApplied reconciles a submitted batch so the page flips to "not
 * modified" without waiting for the reload.
 */
class McpSettingsStateTest {

    private fun detail(name: String, scope: String = "global", enabled: Boolean? = null) =
        DevEcoHttpApi.McpServerDetail(
            name = name,
            config = buildJsonObject {
                put("type", "remote")
                enabled?.let { put("enabled", it) }
            },
            scope = scope,
            overridden = false,
            status = null,
            statusError = null,
        )

    @Test
    fun applyDetailRecomputesTruthAndDropsVanishedServers() {
        val state = McpSettingsState()
        state.applyDetail(listOf(detail("alpha", enabled = true), detail("gone", enabled = true)))
        state.stagedServerEnabled["gone"] = false
        state.toolCache["gone"] = DevEcoHttpApi.McpToolsResponse("gone", "connected", null, emptyList())

        state.applyDetail(listOf(detail("alpha", enabled = false)))

        assertEquals(mapOf("alpha" to false), state.originalEnabled)
        assertTrue(state.serverChanges().isEmpty())
        assertFalse(state.hasPendingIntent("gone"))
        assertFalse(state.toolCache.containsKey("gone"))
    }

    @Test
    fun buildRowsReflectStagingAndToolCounts() {
        val state = McpSettingsState()
        state.applyDetail(listOf(detail("alpha", enabled = true), detail("beta", enabled = false)))
        state.stagedServerEnabled["beta"] = true
        state.toolCache["alpha"] = DevEcoHttpApi.McpToolsResponse(
            "alpha",
            "connected",
            null,
            listOf(DevEcoHttpApi.McpToolInfo("a", "a", "First", emptyList())),
        )

        val rows = state.buildRows("")

        assertEquals(listOf("alpha", "beta"), rows.map { it.name })
        val alpha = rows[0]
        assertTrue(alpha.enabled)
        assertTrue(alpha.checkboxSelected)
        assertFalse(alpha.pendingToggle)
        assertEquals(1, alpha.totalToolsCount)
        val beta = rows[1]
        assertFalse(beta.enabled)
        assertTrue(beta.checkboxSelected)
        assertTrue(beta.pendingToggle)

        assertEquals(listOf("alpha"), state.buildRows("alp").map { it.name })
    }

    @Test
    fun serverChangesSkipsIntentsMatchingFileTruth() {
        val state = McpSettingsState()
        state.applyDetail(listOf(detail("alpha", enabled = true), detail("beta", enabled = false)))
        state.stagedServerEnabled["alpha"] = true
        state.stagedServerEnabled["beta"] = true

        assertEquals(listOf("beta" to true), state.serverChanges())
    }

    @Test
    fun markAppliedReconcilesSubmittedBatch() {
        val state = McpSettingsState()
        state.applyDetail(listOf(detail("alpha", enabled = true)))
        state.stagedServerEnabled["alpha"] = false

        state.markApplied(state.serverChanges())

        assertTrue(state.serverChanges().isEmpty())
        assertFalse(state.hasPendingIntent("alpha"))
        assertFalse(state.buildRows("").single().pendingToggle)
    }

    @Test
    fun enabledFromConfigDefaultsToTrueAndParsesStringBooleans() {
        val state = McpSettingsState()
        assertTrue(state.enabledFromConfig(detail("a")))
        assertFalse(state.enabledFromConfig(detail("a", enabled = false)))
        assertFalse(state.enabledFromConfig(detail("a").copy(config = buildJsonObject { put("enabled", "false") })))
    }
}
