package org.deveco.code.session

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.tool.ToolEditTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/** Core protocol parsing and snapshot capture used by turn undo. */
class ToolEditTrackerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun tracker() = ToolEditTracker("sess-1", tmp.root.absolutePath)

    private fun tool(
        kind: ToolKind = ToolKind.EDIT,
        content: List<ToolCallContent>? = null,
        rawInput: Any? = null,
        rawOutput: Any? = null,
        locations: List<ToolCallLocation>? = null,
        id: String = "tc-1",
        toolName: String? = null,
        status: ToolCallStatus? = null,
    ) = ConversationItem.Assistant.ToolItem.FileMutation(
        SessionUpdate.ToolCall(
            toolCallId = ToolCallId(id),
            title = kind.name.lowercase(),
            kind = kind,
            status = status,
            content = content.orEmpty(),
            locations = locations.orEmpty(),
            _meta = JsonObject(mapOf("toolName" to JsonPrimitive(toolName ?: kind.name.lowercase()))),
            rawInput = (rawInput as? Map<*, *>)?.entries?.associate { (key, value) ->
                key.toString() to JsonPrimitive(value?.toString())
            }?.let(::JsonObject),
            rawOutput = rawOutput as? JsonElement,
        ),
    )

    @Test
    fun `metadata files array is the preferred protocol count source`() {
        val output = buildJsonObject {
            putJsonObject("metadata") {
                putJsonArray("files") {
                    add(
                        buildJsonObject {
                            put("filePath", "a.kt")
                            put("additions", 3)
                            put("deletions", 2)
                        },
                    )
                }
            }
        }

        assertEquals(listOf(ToolEditTracker.FileEdit("a.kt", 3, 2)), tracker().parseEdits(tool(rawOutput = output)))
    }

    @Test
    fun `diff content blocks supply the protocol counts`() {
        val content = listOf(ToolCallContent.Diff(path = "src/a.kt", newText = "one\ntwo", oldText = "one"))

        assertEquals(
            listOf(ToolEditTracker.FileEdit("src/a.kt", 1, 0)),
            tracker().parseEdits(tool(content = content)),
        )
    }

    @Test
    fun `locations without a diff produce unknown counts`() {
        val locations = listOf(ToolCallLocation(path = "src/a.kt"))

        assertEquals(
            listOf(ToolEditTracker.FileEdit("src/a.kt", -1, -1)),
            tracker().parseEdits(tool(locations = locations)),
        )
    }

    @Test
    fun `an ide mcp create that carries only its target still yields that path`() {
        val tool = tool(
            rawInput = mapOf("pathInProject" to "src/new.kt"),
            toolName = "ide_create_new_file",
        )

        assertEquals(
            listOf(ToolEditTracker.FileEdit("src/new.kt", -1, -1)),
            tracker().parseEdits(tool),
        )
    }

    @Test
    fun `a read-only ide tool that only names a path produces no edit`() {
        val tool = tool(
            kind = ToolKind.OTHER,
            rawInput = mapOf("pathInProject" to "src/new.kt"),
            toolName = "ide_open_file_in_editor",
        )

        assertTrue(tracker().parseEdits(tool).isEmpty())
    }

    @Test
    fun `snapshot resolution keeps complete before and after text`() {
        val file = tmp.newFile("a.txt").toPath()
        Files.writeString(file, "one\ntwo\n")
        val tracker = tracker()
        val edits = listOf(ToolEditTracker.FileEdit(file.toString(), 0, 0))
        val tool = tool(rawInput = mapOf("path" to file.toString()))

        tracker.capture(tool, edits)
        Files.writeString(file, "one\ntwo\nthree\n")

        val resolved = tracker.resolve(tool, edits).single()
        assertEquals(1, resolved.additions)
        assertEquals(0, resolved.deletions)
        assertEquals("one\ntwo\n", resolved.beforeText)
        assertEquals("one\ntwo\nthree\n", resolved.afterText)
        assertTrue(resolved.hasFullText)
    }

    @Test
    fun `a completed edit without a pending snapshot rebuilds both full sides`() {
        val file = tmp.newFile("a.txt").toPath()
        val before = "# note\n\nkeep this line\n"
        val after = "# note\n\nkeep this line\n\n222\n"
        val replacement = "keep this line"
        Files.writeString(file, before)
        val tool = tool(
            rawInput = mapOf(
                "filePath" to file.toString(),
                "oldString" to replacement,
                "newString" to "$replacement\n\n222",
            ),
            status = ToolCallStatus.COMPLETED,
        )
        val tracker = tracker()
        val parsed = tracker.parseEdits(tool)

        Files.writeString(file, after)

        val resolved = tracker.resolve(tool, parsed).single()
        assertEquals(before, resolved.beforeText)
        assertEquals(after, resolved.afterText)
        assertTrue(resolved.hasFullText)
        assertEquals(2, resolved.additions)
        assertEquals(0, resolved.deletions)
    }

    @Test
    fun `replaceAll without a captured snapshot never invents a before side`() {
        val file = tmp.newFile("a.txt").toPath()
        Files.writeString(file, "foo bar")
        val tool = tool(
            rawInput = mapOf(
                "filePath" to file.toString(),
                "oldString" to "foo",
                "newString" to "bar",
                "replaceAll" to true,
            ),
            status = ToolCallStatus.COMPLETED,
        )
        val tracker = tracker()
        val parsed = tracker.parseEdits(tool)

        Files.writeString(file, "bar bar")

        val resolved = tracker.resolve(tool, parsed).single()
        assertNull(resolved.beforeText)
        assertFalse(resolved.hasFullText)
    }

    @Test
    fun `binary snapshots keep known existence but expose no writable text`() {
        val file = tmp.newFile("a.bin").toPath()
        Files.write(file, byteArrayOf(1, 0, 2))
        val tracker = tracker()
        val edits = listOf(ToolEditTracker.FileEdit(file.toString(), 0, 0))
        val tool = tool(rawInput = mapOf("path" to file.toString()))

        tracker.capture(tool, edits)
        Files.write(file, byteArrayOf(3, 0, 4))

        val resolved = tracker.resolve(tool, edits).single()
        assertEquals(true, resolved.beforeExists)
        assertEquals(true, resolved.afterExists)
        assertFalse(resolved.hasFullText)
    }

    @Test
    fun `permission capture is idempotent and does not overwrite the first snapshot`() {
        val file = tmp.newFile("a.txt").toPath()
        Files.writeString(file, "v1")
        val tracker = tracker()
        val tool = tool(rawInput = mapOf("filePath" to file.toString(), "content" to "x"))

        tracker.captureFromPermission(tool)
        Files.writeString(file, "v2")
        tracker.captureFromPermission(tool)

        val resolved = tracker.resolve(tool, emptyList()).single()
        assertEquals(file.toString(), resolved.path)
        assertTrue(resolved.additions > 0)
    }

    @Test
    fun `discard drops the captured snapshot`() {
        val file = tmp.newFile("a.txt").toPath()
        Files.writeString(file, "stable")
        val tracker = tracker()
        val edits = listOf(ToolEditTracker.FileEdit(file.toString(), 1, 1))
        val tool = tool(rawInput = mapOf("path" to file.toString()))

        tracker.capture(tool, edits)
        tracker.discard(tool)
        Files.writeString(file, "changed")

        assertEquals(edits, tracker.resolve(tool, edits))
    }

    @Test
    fun `clear drops every captured snapshot`() {
        val file = tmp.newFile("a.txt").toPath()
        Files.writeString(file, "stable")
        val tracker = tracker()
        val edits = listOf(ToolEditTracker.FileEdit(file.toString(), 1, 1))
        val tool = tool(rawInput = mapOf("path" to file.toString()))

        tracker.capture(tool, edits)
        tracker.clear()
        Files.writeString(file, "changed")

        assertEquals(edits, tracker.resolve(tool, edits))
    }
}
