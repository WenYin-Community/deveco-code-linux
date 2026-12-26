package org.deveco.code.session.panel

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class WorkspaceChangeAttributionTest {
    @Test
    fun `a declared path selects one call even when another call is active`() {
        val hub = WorkspaceChangeAttributionHub(clock = { 100 }, caseInsensitivePaths = true)
        hub.setTurnActive("s1", "turn-1")
        hub.noteToolCall(
            "s1",
            "turn-1",
            "call-a",
            buildJsonObject {
                put("filePath", "C:\\Work\\a.txt")
            },
            terminal = false,
            basePath = null,
        )
        hub.noteToolCall(
            "s1",
            "turn-1",
            "call-b",
            buildJsonObject {
                put("filePath", "C:\\Work\\b.txt")
            },
            terminal = false,
            basePath = null,
        )

        assertEquals(
            "call-a",
            hub.resolve("c:/work/A.TXT")?.callId,
        )
        assertNull(hub.resolve("C:\\Work\\hidden.txt"))
    }

    @Test
    fun `concurrent sessions do not each claim the same event`() {
        val hub = WorkspaceChangeAttributionHub(clock = { 100 }, caseInsensitivePaths = true)
        hub.setTurnActive("s1", "turn-1")
        hub.setTurnActive("s2", "turn-2")
        hub.noteToolCall("s1", "turn-1", "c1", "python tool.py", false, "C:/work")
        hub.noteToolCall("s2", "turn-2", "c2", "python tool.py", false, "C:/work")

        assertNull(hub.resolve("C:/work/result.txt"))
    }

    @Test
    fun `a sole active call is turn scoped and a turn without a call cannot claim user writes`() {
        val hub = WorkspaceChangeAttributionHub(clock = { 100 }, caseInsensitivePaths = true)
        hub.setTurnActive("s1", "turn-1")
        hub.noteToolCall("s1", "turn-1", "c1", "opaque-tool", false, "C:/work")

        val call = hub.resolve("C:/work/result.txt")!!
        assertEquals("s1", call.sessionId)
        assertEquals("turn-1", call.turnId)
        assertEquals("c1", call.callId)
        assertEquals(ChangeEvidenceConfidence.TURN_SCOPED, call.confidence)
        assertEquals(ChangeEvidenceBasis.SOLE_ACTIVE_CALL, call.basis)

        hub.noteToolCall("s1", "turn-1", "c1", "opaque-tool", true, "C:/work")
        val turn = WorkspaceChangeAttributionHub(clock = { 100 }, caseInsensitivePaths = true)
        turn.setTurnActive("s1", "turn-1")
        assertNull(turn.resolve("C:/work/result.txt"))
    }

    @Test
    fun `a late event has bounded recent-call attribution and then expires`() {
        var now = 100L
        val hub = WorkspaceChangeAttributionHub(clock = { now }, caseInsensitivePaths = true)
        hub.setTurnActive("s1", "turn-1")
        hub.noteToolCall("s1", "turn-1", "c1", "opaque-tool", terminal = true, basePath = null)

        assertEquals(ChangeEvidenceConfidence.TURN_SCOPED, hub.resolve("C:/work/x.txt")?.confidence)
        assertEquals(ChangeEvidenceBasis.RECENT_CALL, hub.resolve("C:/work/x.txt")?.basis)

        now += 1_501
        hub.setTurnActive("s1", null)
        assertNull(hub.resolve("C:/work/x.txt"))
    }
}
