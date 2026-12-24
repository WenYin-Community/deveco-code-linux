package org.deveco.code.session.ui.messages.tool

import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.failureSummary
import org.deveco.code.session.tool.ToolEditTracker
import org.jetbrains.jewel.ui.icons.AllIconsKeys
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
    fun `mainstream tools use semantic platform icons`() {
        val icons = listOf(
            "bash" to ToolCallIcon.SHELL,
            "shell" to ToolCallIcon.SHELL,
            "pwsh" to ToolCallIcon.SHELL,
            "powershell" to ToolCallIcon.SHELL,
            "cmd" to ToolCallIcon.SHELL,
            "read" to ToolCallIcon.READ,
            "edit" to ToolCallIcon.EDIT,
            "apply_patch" to ToolCallIcon.EDIT,
            "patch" to ToolCallIcon.EDIT,
            "delete" to ToolCallIcon.EDIT,
            "delete_file" to ToolCallIcon.EDIT,
            "remove" to ToolCallIcon.EDIT,
            "move" to ToolCallIcon.EDIT,
            "rename" to ToolCallIcon.EDIT,
            "write" to ToolCallIcon.WRITE,
            "search" to ToolCallIcon.SEARCH,
            "grep" to ToolCallIcon.SEARCH,
            "glob" to ToolCallIcon.SEARCH,
            "websearch" to ToolCallIcon.SEARCH,
            "web_search" to ToolCallIcon.SEARCH,
            "task" to ToolCallIcon.TASK,
            "webfetch" to ToolCallIcon.WEB,
            "todowrite" to ToolCallIcon.TODO,
            "todo_write" to ToolCallIcon.TODO,
            "todoread" to ToolCallIcon.TODO,
            "todo_read" to ToolCallIcon.TODO,
            "skill" to ToolCallIcon.SKILL,
            "question" to ToolCallIcon.QUESTION,
            "ask" to ToolCallIcon.QUESTION,
            "switch_cwd" to ToolCallIcon.DIRECTORY,
            "custom_tool" to ToolCallIcon.TOOL,
        )

        icons.forEach { (name, icon) ->
            assertEquals(icon, ToolItemTestFactory.create(name = name).toolCallPresentation().icon)
        }
        assertEquals(
            AllIconsKeys.General.ExternalTools,
            shellIconKey { throw NoClassDefFoundError("terminal plugin unavailable") },
        )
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
    fun `generic model removes only output from full snapshot state and keeps state fields`() {
        val outputText = "User has answered your questions: done."
        val item = ToolItemTestFactory.create(
            name = "question",
            title = "question",
            text = "",
            rawOutput = JsonObject(
                mapOf(
                    "status" to JsonPrimitive("completed"),
                    "input" to JsonObject(mapOf("questions" to JsonPrimitive("pick one"))),
                    "output" to JsonPrimitive(outputText),
                    "title" to JsonPrimitive("question"),
                    "metadata" to
                        JsonObject(mapOf("answers" to JsonPrimitive("满意"), "truncated" to JsonPrimitive(false))),
                    "time" to JsonPrimitive(1234),
                ),
            ),
        )
        val output = GenericToolModel(item, "question").output
        assertTrue(output.startsWith(outputText))
        listOf(
            "\"status\":\"completed\"",
            "\"input\":",
            "\"title\":\"question\"",
            "\"metadata\":",
            "\"time\":1234",
        ).forEach { field ->
            assertTrue("missing $field in $output", output.contains(field))
        }
        assertTrue("\"output\":" !in output)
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

        val row = EditToolModel(item).rows.single()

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

        val row = EditToolModel(item).rows.single()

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

    @Test
    fun `tool presentation preserves baseline details and fallbacks`() {
        val shell = ToolItemTestFactory.create(
            name = "bash",
            title = "Run command",
            status = ToolCallStatus.IN_PROGRESS,
            rawInput = JsonObject(mapOf("command" to JsonPrimitive("deveccoli build"))),
        )
        val read = ToolItemTestFactory.create(
            name = "read",
            title = "Read file",
            rawInput = JsonObject(mapOf("filePath" to JsonPrimitive("/project/Main.ets"))),
        )
        val grep = ToolItemTestFactory.create(
            name = "grep",
            title = "Search content",
            kind = ToolKind.SEARCH,
            rawInput = JsonObject(mapOf("pattern" to JsonPrimitive("TodoCrud"))),
        )
        val glob = ToolItemTestFactory.create(
            name = "glob",
            title = "Search files",
            kind = ToolKind.SEARCH,
            rawInput = JsonObject(mapOf("pattern" to JsonPrimitive("**/*.ets"))),
        )
        val generic = ToolItemTestFactory.create(
            name = "custom_tool",
            title = "Custom action",
        )
        val fallbackToTitle = ToolItemTestFactory.create(
            name = "read",
            title = "Read file",
        )
        val fallbackToName = ToolItemTestFactory.create(
            name = "custom_tool",
            title = "",
        )

        assertEquals("deveccoli build", shell.toolCallPresentation().detail)
        assertEquals("Main.ets", read.toolCallPresentation().detail)
        assertEquals("TodoCrud", grep.toolCallPresentation().detail)
        assertEquals("**/*.ets", glob.toolCallPresentation().detail)
        assertEquals("custom_tool", generic.toolCallPresentation().detail)
        assertNull(fallbackToTitle.toolCallPresentation().detail)
        assertEquals("custom_tool", fallbackToName.toolCallPresentation().detail)
    }

    @Test
    fun `question presentation uses a single line question summary`() {
        fun question(vararg prompts: String): ToolItem = ToolItemTestFactory.create(
            name = "question",
            rawInput = JsonObject(
                mapOf(
                    "questions" to JsonArray(
                        prompts.map { prompt ->
                            JsonObject(mapOf("question" to JsonPrimitive(prompt)))
                        },
                    ),
                ),
            ),
        )

        assertEquals(
            "接下来想让我做什么？ 继续",
            question(" 接下来想让我做什么？\n 继续 ").toolCallPresentation().detail,
        )
        assertEquals(
            "第一问 (+2)",
            question("第一问", "第二问", "第三问").toolCallPresentation().detail,
        )
        assertNull(question().toolCallPresentation().detail)
        assertNull(question("  \n ").toolCallPresentation().detail)
        val model = QuestionToolModel(question("接下来想让我做什么？"))
        assertEquals(
            "${MyMessageBundle.message("question.completed")} 接下来想让我做什么？",
            model.presentation.displayText(),
        )
        assertEquals(
            MyMessageBundle.message("question.completed"),
            model.presentation.completedLabel,
        )
        val answered = ToolItemTestFactory.create(
            name = "question",
            text = "User has answered your questions",
            rawOutput = JsonObject(
                mapOf(
                    "status" to JsonPrimitive("completed"),
                    "input" to JsonObject(mapOf("questions" to JsonArray(emptyList()))),
                    "metadata" to JsonObject(mapOf("answers" to JsonArray(emptyList()))),
                ),
            ),
        )
        assertEquals("User has answered your questions", QuestionToolModel(answered).output)
    }

    @Test
    fun `activity and card titles share the same tool presentation`() {
        val running = ToolItemTestFactory.create(
            name = "bash",
            title = "Run command",
            status = ToolCallStatus.IN_PROGRESS,
            rawInput = JsonObject(mapOf("command" to JsonPrimitive("deveccoli build"))),
        )
        val completed = ToolItemTestFactory.create(
            name = "read",
            title = "Read file",
            status = ToolCallStatus.COMPLETED,
            rawInput = JsonObject(mapOf("filePath" to JsonPrimitive("/project/Main.ets"))),
        )
        val failed = ToolItemTestFactory.create(
            name = "custom_tool",
            title = "Custom action",
            status = ToolCallStatus.FAILED,
        )
        val glob = ToolItemTestFactory.create(
            name = "glob",
            title = "Search files",
            status = ToolCallStatus.COMPLETED,
            rawInput = JsonObject(mapOf("pattern" to JsonPrimitive("TodoCrud"))),
        )

        assertEquals(ToolCallState.RUNNING, running.toolCallPresentation().state)
        assertEquals(
            "${MyMessageBundle.message("command.running", "...")} deveccoli build",
            running.toolCallTitle(),
        )
        assertEquals(
            "${MyMessageBundle.message("read.ran")} Main.ets",
            completed.toolCallTitle(),
        )
        assertEquals(
            "${MyMessageBundle.message("tool.failed")} custom_tool",
            failed.toolCallTitle(),
        )
        assertEquals(
            "${MyMessageBundle.message("search.files.ran")} TodoCrud",
            glob.toolCallTitle(),
        )
        listOf(running, completed, failed, glob).forEach { item ->
            assertEquals(item.toolCallPresentation().displayText(), item.toolCallTitle())
        }
    }

    @Test
    fun `representative tools preserve running completed and failed baseline prefixes`() {
        fun create(name: String, status: ToolCallStatus, detail: String): ToolItem {
            val rawInput = when (name) {
                "bash" -> JsonObject(mapOf("command" to JsonPrimitive(detail)))
                "read" -> JsonObject(mapOf("filePath" to JsonPrimitive("/project/$detail")))
                "glob" -> JsonObject(mapOf("pattern" to JsonPrimitive(detail)))
                else -> null
            }
            return ToolItemTestFactory.create(
                name = name,
                title = if (name == "glob") "Search files" else name,
                status = status,
                rawInput = rawInput,
            )
        }

        val cases = buildList<Triple<ToolItem, String, String>> {
            listOf(
                ToolCallStatus.IN_PROGRESS to "command.running",
                ToolCallStatus.COMPLETED to "command.ran",
                ToolCallStatus.FAILED to "command.failed",
            ).forEach { (status, key) ->
                add(Triple(create("bash", status, "deveccoli build"), key, "deveccoli build"))
            }
            listOf(
                ToolCallStatus.IN_PROGRESS to "read.running",
                ToolCallStatus.COMPLETED to "read.ran",
                ToolCallStatus.FAILED to "read.failed",
            ).forEach { (status, key) ->
                add(Triple(create("read", status, "Main.ets"), key, "Main.ets"))
            }
            listOf(
                ToolCallStatus.IN_PROGRESS to "search.files.running",
                ToolCallStatus.COMPLETED to "search.files.ran",
                ToolCallStatus.FAILED to "search.files.failed",
            ).forEach { (status, key) ->
                add(Triple(create("glob", status, "TodoCrud"), key, "TodoCrud"))
            }
            listOf(
                ToolCallStatus.IN_PROGRESS to "tool.running",
                ToolCallStatus.COMPLETED to "tool.ran",
                ToolCallStatus.FAILED to "tool.failed",
            ).forEach { (status, key) ->
                add(Triple(create("custom_tool", status, ""), key, "custom_tool"))
            }
        }

        cases.forEach { (item, messageKey, detail) ->
            val prefix = if (item.toolCallPresentation().state == ToolCallState.RUNNING) {
                MyMessageBundle.message(messageKey, "...")
            } else {
                MyMessageBundle.message(messageKey)
            }
            assertEquals("$prefix $detail", item.toolCallTitle())
        }
    }

    @Test
    fun `bash model preserves a complete command without output`() {
        val command = "cd /tmp/project && sed -i '' 's/old/new/' src/Main.ets"
        val model = BashToolModel(
            ToolItemTestFactory.create(
                name = "bash",
                title = "Run command",
                text = "",
                status = ToolCallStatus.COMPLETED,
                rawInput = JsonObject(mapOf("command" to JsonPrimitive(command))),
            ),
        )

        assertEquals(command, model.command)
        assertEquals("", model.output)
    }

    @Test
    fun `non-zero bash exit code marks the presentation failed`() {
        val command = "false"
        fun model(exit: Int): BashToolModel = BashToolModel(
            ToolItemTestFactory.create(
                name = "bash",
                title = "Run command",
                text = "",
                status = ToolCallStatus.COMPLETED,
                rawInput = JsonObject(mapOf("command" to JsonPrimitive(command))),
                rawOutput = JsonObject(
                    mapOf("metadata" to JsonObject(mapOf("exit" to JsonPrimitive(exit)))),
                ),
            ),
        )

        assertEquals(ToolCallState.COMPLETED, model(0).presentation.state)
        assertEquals(ToolCallState.FAILED, model(2).presentation.state)
        assertEquals(
            "${MyMessageBundle.message("command.failed")} $command",
            model(2).presentation.displayText(),
        )
    }
}
