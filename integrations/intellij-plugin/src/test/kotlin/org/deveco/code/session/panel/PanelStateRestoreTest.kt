package org.deveco.code.session.panel

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Restore sanitization: a state file can carry tab kinds this build lacks
 * (written by a newer build, then round-tripped through one without them),
 * which Gson restores as null fields.
 */
internal class PanelStateRestoreTest {
    private val gson = Gson()

    @Test
    fun `tab with a missing or unknown type is dropped on restore`() {
        val restored = gson.fromJson(
            """
            {"opened":true,"activeTabId":"t1","tabs":[
              {"id":"t0","title":"module.json5"},
              {"id":"t1","type":"FILE","title":"module.json5"},
              {"id":"t2","type":"NO_SUCH_KIND","title":"gone.ets"}]}
            """.trimIndent(),
            PanelState::class.java,
        ).withRestorableTabs()

        assertEquals(listOf("t1"), restored.tabs.map { it.id })
        assertEquals("t1", restored.activeTabId)
    }

    @Test
    fun `dropped tabs take their per-tab state and a dangling active id with them`() {
        val restored = gson.fromJson(
            """
            {"activeTabId":"t0","tabs":[{"id":"t0","title":"module.json5"}],
             "tabStates":{"t0":{"draft":"x"},"t1":{"draft":"y"}}}
            """.trimIndent(),
            PanelState::class.java,
        ).withRestorableTabs()

        assertEquals(0, restored.tabs.size)
        assertNull(restored.activeTabId)
        assertEquals(0, restored.tabStates.size)
    }

    @Test
    fun `well-formed state passes through untouched`() {
        val state = PanelStateMachine.openView(PanelState(), PanelTabType.CHANGES) { "t1" }

        assertSame(state, state.withRestorableTabs())
    }
}
