package org.deveco.code.session.ui.messages.tool

import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.session.model.conversation.failureSummary
import org.deveco.code.session.tool.ToolEditTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ToolCardModelTest {
    @Test
    fun `tool header state distinguishes running completed and failed`() {
        val running = ToolItemTestFactory.create(status = ToolCallStatus.IN_PROGRESS)
        val completed = ToolItemTestFactory.create(status = ToolCallStatus.COMPLETED)
        val failed = ToolItemTestFactory.create(status = ToolCallStatus.FAILED)

        assertEquals(ToolCallState.RUNNING, running.toolCallState())
        assertEquals(ToolCallState.COMPLETED, completed.toolCallState())
        assertEquals(ToolCallState.FAILED, failed.toolCallState())
    }

    @Test
    fun `failed single file item exposes the first error line`() {
        val failed = ToolItemTestFactory.create(
            status = ToolCallStatus.FAILED,
            rawOutput = JsonObject(
                mapOf(
                    "error" to JsonObject(
                        mapOf(
                            "message" to JsonPrimitive("Permission denied\nRetry the operation"),
                        ),
                    ),
                ),
            ),
        )
        val completed = ToolItemTestFactory.create(
            status = ToolCallStatus.COMPLETED,
            rawOutput = JsonObject(mapOf("error" to JsonPrimitive("Ignored"))),
        )

        assertEquals("Permission denied", failed.failureSummary())
        assertNull(completed.failureSummary())
    }

    @Test
    fun `search models expose only their own parameters`() {
        val grep = ToolItemTestFactory.create(
            name = "grep",
            kind = ToolKind.SEARCH,
            text = "Found 1 match\npath:Line 2: hit",
            rawInput = JsonObject(mapOf("pattern" to JsonPrimitive("needle"))),
        )
        val glob = ToolItemTestFactory.create(
            name = "glob",
            kind = ToolKind.SEARCH,
            text = "src/A.ets\nsrc/B.ets",
            rawInput = JsonObject(mapOf("pattern" to JsonPrimitive("**/*.ets"))),
        )

        assertEquals("needle", GrepToolModel(grep).pattern)
        assertEquals("**/*.ets", GlobToolModel(glob).pattern)
        assertEquals(listOf("src/A.ets", "src/B.ets"), GlobToolModel(glob).paths)
    }

    @Test
    fun `target models expose paths commands and descriptions`() {
        val read = ToolItemTestFactory.create(
            name = "read",
            kind = ToolKind.READ,
            locations = listOf(ToolCallLocation(path = "Main.ets")),
            rawInput = JsonObject(
                mapOf(
                    "filePath" to JsonPrimitive("/project/Main.ets"),
                    "offset" to JsonPrimitive(4),
                    "limit" to JsonPrimitive(3),
                ),
            ),
        )
        val bash = ToolItemTestFactory.create(
            name = "bash",
            kind = ToolKind.EXECUTE,
            rawInput = JsonObject(mapOf("command" to JsonPrimitive("hvigorw assembleHap"))),
        )
        val task = ToolItemTestFactory.create(
            name = "task",
            kind = ToolKind.THINK,
            rawInput = JsonObject(mapOf("description" to JsonPrimitive("Inspect tests"))),
        )
        val fetch = ToolItemTestFactory.create(
            name = "webfetch",
            kind = ToolKind.FETCH,
            rawInput = JsonObject(
                mapOf(
                    "url" to JsonPrimitive("https://example.com"),
                    "format" to JsonPrimitive("markdown"),
                ),
            ),
        )
        val switchCwd = ToolItemTestFactory.create(
            name = "switch_cwd",
            rawInput = JsonObject(mapOf("project_path" to JsonPrimitive("/workspace/app"))),
        )

        assertEquals(listOf("/project/Main.ets"), ReadToolModel(read).paths)
        assertEquals(4, ReadToolModel(read).location?.offset)
        assertEquals(3, ReadToolModel(read).location?.limit)
        assertEquals("hvigorw assembleHap", BashToolModel(bash).command)
        assertEquals("Inspect tests", SubagentToolModel(task).description)
        assertEquals("https://example.com", WebFetchToolModel(fetch).url)
        assertEquals(true, WebFetchToolModel(fetch).markdown)
        assertEquals("/workspace/app", SwitchCwdToolModel(switchCwd).target)
    }

    @Test
    fun `generic model prefers content and unwraps structured output`() {
        val contentOnly = ToolItemTestFactory.create(
            name = "custom_tool",
            title = "Custom action",
            text = "tool result",
        )
        val structured = ToolItemTestFactory.create(
            name = "custom_tool",
            title = "Custom action",
            text = "",
            rawOutput = JsonObject(
                mapOf(
                    "state" to JsonObject(
                        mapOf(
                            "output" to JsonPrimitive("state result"),
                            "metadata" to JsonObject(mapOf("source" to JsonPrimitive("mcp"))),
                        ),
                    ),
                ),
            ),
        )

        assertEquals("tool result", GenericToolModel(contentOnly, "custom_tool").output)
        assertEquals("custom_tool", GenericToolModel(structured, "custom_tool").name)
        assertTrue(GenericToolModel(structured, "custom_tool").output.startsWith("state result"))
        assertTrue(GenericToolModel(structured, "custom_tool").output.contains("\"source\":\"mcp\""))
    }

    @Test
    fun `complete equal write tracker stays zero`() {
        val body = (1..15).joinToString("\n", postfix = "\n") { "line $it" }
        val item = ToolItemTestFactory.create(
            name = "write",
            kind = ToolKind.EDIT,
            locations = listOf(ToolCallLocation(path = "entry/Index.ets")),
            rawInput = JsonObject(
                mapOf(
                    "filePath" to JsonPrimitive("entry/Index.ets"),
                    "content" to JsonPrimitive(body),
                ),
            ),
            rawOutput = JsonObject(
                mapOf(
                    "metadata" to JsonObject(
                        mapOf(
                            "filepath" to JsonPrimitive("entry/Index.ets"),
                            "exists" to JsonPrimitive(true),
                        ),
                    ),
                ),
            ),
        ) as org.deveco.code.session.model.conversation.ConversationItem.Assistant.ToolItem.FileMutation
        item.setFileEdits(
            listOf(
                ToolEditTracker.FileEdit(
                    path = "entry/Index.ets",
                    additions = 0,
                    deletions = 0,
                    beforeText = body,
                    afterText = body,
                ),
            ),
        )

        val row = EditToolModel(item, write = true).rows.single()

        assertEquals(0, row.additions)
        assertEquals(0, row.deletions)
    }

    @Test
    fun `incomplete zero write tracker falls back to content`() {
        val body = (1..15).joinToString("\n", postfix = "\n") { "line $it" }
        val item = ToolItemTestFactory.create(
            name = "write",
            kind = ToolKind.EDIT,
            locations = listOf(ToolCallLocation(path = "entry/Index.ets")),
            rawInput = JsonObject(
                mapOf(
                    "filePath" to JsonPrimitive("entry/Index.ets"),
                    "content" to JsonPrimitive(body),
                ),
            ),
        ) as org.deveco.code.session.model.conversation.ConversationItem.Assistant.ToolItem.FileMutation
        item.setFileEdits(
            listOf(
                ToolEditTracker.FileEdit(
                    path = "entry/Index.ets",
                    additions = 0,
                    deletions = 0,
                ),
            ),
        )

        val row = EditToolModel(item, write = true).rows.single()

        assertEquals(15, row.additions)
        assertEquals(0, row.deletions)
    }

    @Test
    fun `single file mutation model exposes its clickable location`() {
        val item = ToolItemTestFactory.create(
            name = "edit",
            kind = ToolKind.EDIT,
            locations = listOf(ToolCallLocation(path = "Index.ets")),
            rawInput = JsonObject(mapOf("filePath" to JsonPrimitive("entry/Index.ets"))),
        )

        val location = EditToolModel(item).location

        assertEquals("entry/Index.ets", location?.path)
    }
}
