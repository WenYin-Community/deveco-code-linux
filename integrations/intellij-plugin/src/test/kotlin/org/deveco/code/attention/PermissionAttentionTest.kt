package org.deveco.code.attention

import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.PermissionOptionId
import com.agentclientprotocol.model.PermissionOptionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder

class PermissionAttentionTest {

    @Test
    fun `maps option ids to choices and marks rejects`() {
        val options =
            listOf(
                PermissionOption(PermissionOptionId("allow_once"), "允许一次", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption(PermissionOptionId("reject_once"), "拒绝一次", PermissionOptionKind.REJECT_ONCE),
            )
        val choices = permissionAttentionChoices(options) { it }
        assertEquals(listOf("allow_once", "reject_once"), choices.map { it.id })
        assertEquals(listOf(false, true), choices.map { it.isReject })
    }

    @Test
    fun `drops blank ids and labels`() {
        val options =
            listOf(
                PermissionOption(PermissionOptionId("a"), "A", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption(PermissionOptionId("b"), "", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption(PermissionOptionId(""), "C", PermissionOptionKind.ALLOW_ONCE),
            )
        assertEquals(listOf("a"), permissionAttentionChoices(options) { it }.map { it.id })
    }

    @Test
    fun `drops ids that cannot round-trip through a toast activation`() {
        val options =
            listOf(
                PermissionOption(PermissionOptionId("allow once"), "A", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption(PermissionOptionId("允许"), "B", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption(PermissionOptionId("x".repeat(65)), "C", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption(PermissionOptionId("ok:1"), "D", PermissionOptionKind.ALLOW_ONCE),
            )
        assertEquals(listOf("ok:1"), permissionAttentionChoices(options) { it }.map { it.id })
    }

    @Test
    fun `every rendered choice parses back to its option id`() {
        val options =
            listOf(
                PermissionOption(PermissionOptionId("allow_once"), "A", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption(PermissionOptionId("reject:once-2"), "B", PermissionOptionKind.REJECT_ONCE),
            )
        permissionAttentionChoices(options) { it }.forEach { choice ->
            val encoded = URLEncoder.encode(choice.id, "UTF-8")
            val parsed =
                AttentionActivation.parseAction(
                    "deveco-attention://open?sessionId=ses1&answer=$encoded",
                )
            assertEquals(AttentionAction.Answer(choice.id), parsed?.second)
        }
    }

    @Test
    fun `translates labels through the provided mapper`() {
        val options =
            listOf(PermissionOption(PermissionOptionId("a"), "Allow", PermissionOptionKind.ALLOW_ONCE))
        assertEquals("允许", permissionAttentionChoices(options) { "允许" }.single().label)
    }
}
