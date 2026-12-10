package org.deveco.code.session

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class EditAdmissionDecisionTest {
    private fun message(id: String, role: String = "user") =
        DevEcoHttpApi.SessionMessageTime(id = id, role = role, createdAt = 1L, completedAt = null)

    @Test
    fun `missing message with pending revert is uncertain`() {
        assertNull(resolveEditAdmissionProof(emptyList(), "msg_edit"))
    }

    @Test
    fun `lookup failure is uncertain`() {
        assertNull(resolveEditAdmissionProof(null, "msg_edit"))
    }

    @Test
    fun `exact message id proves admission`() {
        assertTrue(
            resolveEditAdmissionProof(
                listOf(message("msg_edit")),
                "msg_edit",
            ) == true,
        )
    }

    @Test
    fun `unrelated newer user message does not prove admission`() {
        assertNull(
            resolveEditAdmissionProof(
                listOf(message("msg_background")),
                "msg_edit",
            ),
        )
    }

    @Test
    fun `cleaned backend revert alone is uncertain`() {
        assertNull(resolveEditAdmissionProof(emptyList(), "msg_edit"))
    }

    @Test
    fun `edit message id fits the backend task header budget`() {
        val ids = List(100) { newEditMessageId() }
        assertEquals(100, ids.toSet().size)
        assertTrue(ids.all { it.startsWith("msg_") })
        assertTrue(ids.all { it.length <= 30 })
    }
}
