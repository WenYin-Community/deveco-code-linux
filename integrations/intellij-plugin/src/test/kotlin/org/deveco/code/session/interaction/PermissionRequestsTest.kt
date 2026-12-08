package org.deveco.code.session.interaction

import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.PermissionOptionId
import com.agentclientprotocol.model.PermissionOptionKind
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionRequest
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.interaction.InteractionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionRequestsTest {
    private val host = InteractionTestHost()

    private fun option(id: String, name: String, kind: PermissionOptionKind = PermissionOptionKind.ALLOW_ONCE) =
        PermissionOption(PermissionOptionId(id), name, kind)

    private fun request(
        title: String,
        options: List<PermissionOption>,
        rawInput: JsonElement? = null,
        locations: List<ToolCallLocation>? = null,
    ) = RequestPermissionRequest(
        sessionId = SessionId("session"),
        toolCall = SessionUpdate.ToolCallUpdate(
            toolCallId = ToolCallId("tool"),
            title = title,
            kind = ToolKind.READ,
            status = ToolCallStatus.PENDING,
            rawInput = rawInput,
            locations = locations,
        ),
        options = options,
    )

    @Test
    fun `empty options cancel without rendering a card`() = runBlocking {
        val response = PermissionRequests(host).handle(request("Read file", emptyList()))

        assertSame(RequestPermissionOutcome.Cancelled, response?.outcome)
        assertEquals(1, host.capturedPermissions)
        assertTrue(host.appended.isEmpty())
    }

    @Test
    fun `auto approve selects allow once and skips reject`() = runBlocking {
        val requests = PermissionRequests(host, autoApprove = { true })
        val response = requests.handle(
            request(
                "Read file",
                listOf(
                    option("reject", "Reject", PermissionOptionKind.REJECT_ONCE),
                    option("always", "Always allow", PermissionOptionKind.ALLOW_ALWAYS),
                    option("allow", "Allow once"),
                ),
            ),
        )

        val selected = response?.outcome as RequestPermissionOutcome.Selected
        assertEquals("allow", selected.optionId.value)
        assertEquals(1, host.capturedPermissions)
        assertTrue(host.appended.isEmpty())
        assertEquals(0, requests.pendingCount)
    }

    @Test
    fun `mismatched or disposed sessions are ignored`() = runBlocking {
        val mismatched = RequestPermissionRequest(
            sessionId = SessionId("other"),
            toolCall = SessionUpdate.ToolCallUpdate(ToolCallId("tool"), "Read file"),
            options = listOf(option("allow", "Allow once")),
        )
        assertEquals(null, PermissionRequests(host).handle(mismatched))

        host.disposed = true
        assertEquals(null, PermissionRequests(host).handle(request("Read file", listOf(option("allow", "Allow once")))))
        assertEquals(0, host.capturedPermissions)
    }

    @Test
    fun `allow keeps existing success card behavior`() = runBlocking {
        val requests = PermissionRequests(host)
        val response = async(Dispatchers.Unconfined) {
            requests.handle(
                request(
                    "Read file",
                    listOf(
                        option("allow", "Allow once"),
                        option("reject", "Reject", PermissionOptionKind.REJECT_ONCE),
                    ),
                ),
            )
        }
        val message = host.appended.single() as ConversationItem.System
        val permission = host.conversation.permissionInteraction(message.id)!!

        requests.select(message.id, permission.options.first().id)

        val selected = response.await()?.outcome as RequestPermissionOutcome.Selected
        val displayName = translatePermissionOption("Allow once")
        assertEquals("allow", selected.optionId.value)
        assertEquals(displayName, host.conversation.permissionInteraction(message.id)?.selectedOption?.label)
        assertEquals(
            MyMessageBundle.message("session.permission.success.title", "Read file", displayName),
            (host.message(message.id) as ConversationItem.System).title,
        )
        assertEquals(
            InteractionState.ACCEPTED,
            host.conversation.permissionInteraction(message.id)?.state,
        )
        assertEquals(0, requests.pendingCount)
    }

    @Test
    fun `reject keeps denied marker and cancels response`() = runBlocking {
        val requests = PermissionRequests(host)
        val response = async(Dispatchers.Unconfined) {
            requests.handle(
                request(
                    "Read file",
                    listOf(
                        option("allow", "Allow once"),
                        option("reject", "Reject", PermissionOptionKind.REJECT_ONCE),
                    ),
                ),
            )
        }
        val message = host.appended.single() as ConversationItem.System
        val permission = host.conversation.permissionInteraction(message.id)!!
        requests.select(message.id, permission.options.last().id)

        assertSame(RequestPermissionOutcome.Cancelled, response.await()?.outcome)
        assertEquals(
            InteractionState.REJECTED,
            host.conversation.permissionInteraction(message.id)?.state,
        )
        assertEquals(
            MyMessageBundle.message("session.permission.denied.title", "Read file"),
            (host.message(message.id) as ConversationItem.System).title,
        )
        assertEquals(0, requests.pendingCount)
    }

    @Test
    fun `always allow external directory shows concrete scope`() = runBlocking {
        val request = request(
            title = "external_directory",
            options = listOf(option("always", "Always allow", PermissionOptionKind.ALLOW_ALWAYS)),
            rawInput = buildJsonObject { put("parentDir", "/workspace/shared") },
        )
        val requests = PermissionRequests(host)
        val response = async(Dispatchers.Unconfined) { requests.handle(request) }
        val message = host.appended.single() as ConversationItem.System

        val permission = host.conversation.permissionInteraction(message.id)!!
        requests.select(message.id, permission.options.single().id)
        response.await()

        val updated = host.message(message.id) as ConversationItem.System
        assertEquals(
            MyMessageBundle.message(
                "session.permission.always.scope.external_directory",
                "/workspace/shared/*",
            ),
            updated.text,
        )
    }

    @Test
    fun `cancel pending completes all responses and clears choices`() = runBlocking {
        val requests = PermissionRequests(host)
        val first = async(Dispatchers.Unconfined) {
            requests.handle(request("First", listOf(option("allow-1", "Allow once"))))
        }
        val second = async(Dispatchers.Unconfined) {
            requests.handle(request("Second", listOf(option("allow-2", "Allow once"))))
        }
        assertEquals(2, host.conversation.permissionInteractions.size)

        requests.cancelPending()

        assertSame(RequestPermissionOutcome.Cancelled, first.await()?.outcome)
        assertSame(RequestPermissionOutcome.Cancelled, second.await()?.outcome)
        assertTrue(
            host.conversation.permissionInteractions.values.all { it.state == InteractionState.CANCELLED },
        )
        assertEquals(0, requests.pendingCount)
    }

    @Test
    fun `permission detail keeps current target ordering and external scope hint`() {
        val request = request(
            title = "external_directory",
            options = listOf(option("always", "Always allow", PermissionOptionKind.ALLOW_ALWAYS)),
            rawInput = buildJsonObject {
                put("filepath", "/workspace/shared/file.kt")
                put("input", buildJsonObject { put("parentDir", "/workspace/shared") })
            },
            locations = listOf(ToolCallLocation("/workspace/shared/file.kt")),
        )

        val lines = permissionDetail(request).lines()

        assertEquals("/workspace/shared", lines.first())
        assertEquals(
            MyMessageBundle.message("session.permission.always.hint.external_directory"),
            lines.last(),
        )
    }

    @Test
    fun `unknown permission option names remain unchanged`() {
        assertEquals("Custom choice", translatePermissionOption("Custom choice"))
        assertNotNull(cancelledPermission())
        assertTrue(host.conversation.permissionInteractions.isEmpty())
    }
}
