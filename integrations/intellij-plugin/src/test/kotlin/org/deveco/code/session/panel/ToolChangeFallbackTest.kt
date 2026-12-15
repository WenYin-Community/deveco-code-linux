package org.deveco.code.session.panel

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.isFileEdit
import org.deveco.code.session.model.conversation.mergeConversationToolItem
import org.deveco.code.session.tool.ToolEditTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Core non-git change aggregation, turn window, and undo snapshot behavior. */
internal class ToolChangeFallbackTest {
    @Test
    fun `several touches of one file diff the original side against the latest side`() {
        val first = editCard(
            path = "entry/Index.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/Index.ets")
                put("oldString", "a")
                put("newString", "b")
            },
            rawOutput = fileDiffOutput("entry/Index.ets", "@@ -1 +1 @@\n-a\n+b\n", 1, 1),
            createdAt = 100L,
        )
        val second = editCard(
            id = "tool-2",
            path = "entry/Index.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/Index.ets")
                put("oldString", "b")
                put("newString", "c")
            },
            rawOutput = fileDiffOutput("entry/Index.ets", "@@ -1 +1 @@\n-b\n+c\n", 1, 1),
            createdAt = 200L,
        )

        val entry = toolChangeEntries(listOf(second, first)).single()

        assertEquals(1, entry.additions)
        assertEquals(1, entry.deletions)
        assertEquals("a\n", entry.beforeText)
        assertEquals("c\n", entry.afterText)
    }

    @Test
    fun `creating fifty lines then deleting twenty reports thirty additions and zero deletions`() {
        val original = (1..50).joinToString("\n", postfix = "\n") { "line $it" }
        val latest = (21..50).joinToString("\n", postfix = "\n") { "line $it" }
        val created = editCard(
            path = "entry/Large.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/Large.ets")
                put("content", original)
            },
            rawOutput = fileDiffOutput("entry/Large.ets", fullPatch("", original), 50, 0),
            createdAt = 100L,
        )
        val trimmed = editCard(
            id = "tool-2",
            path = "entry/Large.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/Large.ets")
                put("content", latest)
            },
            rawOutput = fileDiffOutput("entry/Large.ets", fullPatch(original, latest), 30, 0),
            createdAt = 200L,
        )

        val entry = toolChangeEntries(listOf(created, trimmed)).single()

        assertEquals(ChangeStatus.ADDED, entry.status)
        assertEquals(30, entry.additions)
        assertEquals(0, entry.deletions)
        assertNull(entry.beforeText)
        assertEquals(latest, entry.afterText)
    }

    @Test
    fun `apply_patch records add update and delete per file`() {
        val card = editCard(
            path = "a.ets",
            rawInput = buildJsonObject { put("patchText", "*** Begin Patch") },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    putJsonArray("files") {
                        addFile("a.ets", "add", 3, 0)
                        addFile("b.ets", "update", 1, 2)
                        addFile("c.ets", "delete", 0, 5)
                    }
                }
            },
            createdAt = 100L,
        )

        val entries = toolChangeEntries(listOf(card)).associateBy { it.path }

        assertEquals(ChangeStatus.ADDED, entries.getValue("a.ets").status)
        assertEquals(ChangeStatus.MODIFIED, entries.getValue("b.ets").status)
        assertEquals(ChangeStatus.DELETED, entries.getValue("c.ets").status)
        assertEquals(3, entries.getValue("a.ets").additions)
        assertEquals(5, entries.getValue("c.ets").deletions)
    }

    @Test
    fun `a whole-file write with no patch and no counts reports its real added lines`() {
        val body = "export class AppConstants {\n  static readonly APP_NAME: string = '面板验证';\n}\n"
        val card = editCard(
            path = "entry/common/Constants.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/common/Constants.ets")
                put("content", body)
            },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    put("filepath", "entry/common/Constants.ets")
                    put("exists", false)
                }
            },
            createdAt = 100L,
        )

        val entry = toolChangeEntries(listOf(card)).single()

        assertEquals(ChangeStatus.ADDED, entry.status)
        assertEquals(3, entry.additions)
        assertEquals(0, entry.deletions)
        assertNull(entry.beforeText)
        assertEquals(body, entry.afterText)
    }

    @Test
    fun `a file created and edited in one turn reports its complete diff everywhere`() {
        val initial = "one\ntwo\nthree\nfour\nfive\n"
        val latest = "one\nTWO\nthree\nfour\nfive\n"
        val cards = listOf(
            userCard("u1", "create and edit"),
            editCard(
                path = "entry/Index.ets",
                rawInput = buildJsonObject {
                    put("filePath", "entry/Index.ets")
                    put("content", initial)
                },
                rawOutput = buildJsonObject {
                    putJsonObject("metadata") {
                        put("filepath", "entry/Index.ets")
                        put("exists", false)
                    }
                },
                createdAt = 10L,
            ),
            editCard(
                path = "entry/Index.ets",
                rawInput = buildJsonObject {
                    put("filePath", "entry/Index.ets")
                    put("oldString", "two\n")
                    put("newString", "TWO\n")
                },
                rawOutput = fileDiffOutput("entry/Index.ets", "@@ -2 +2 @@\n-two\n+TWO\n", 1, 1),
                createdAt = 20L,
                id = "tool-2",
                fileEdits = listOf(
                    ToolEditTracker.FileEdit(
                        path = "entry/Index.ets",
                        additions = 1,
                        deletions = 1,
                        beforeText = initial,
                        afterText = latest,
                        beforeExists = true,
                        afterExists = true,
                    ),
                ),
            ),
        )

        val aggregated = toolChangeEntries(cards).single()
        val rebuilt = reconstructTurnChangeSnapshots(cards, basePath = null).getValue(0).single()
        val lastTurn = lastChangedTurnChangeEntries(
            cards,
            turnActive = false,
            turnChanges = emptyMap(),
            basePath = null,
        ).single()

        listOf(aggregated, rebuilt, lastTurn).forEach { entry ->
            assertEquals(ChangeStatus.ADDED, entry.status)
            assertEquals(5, entry.additions)
            assertEquals(0, entry.deletions)
            assertEquals(false, entry.beforeExists)
            assertEquals(true, entry.afterExists)
            assertEquals(latest, entry.afterText)
        }
    }

    @Test
    fun `a complete zero zero write tracker stays zero`() {
        val body = (1..15).joinToString("\n", postfix = "\n") { "line $it" }
        val card = editCard(
            path = "entry/Index.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/Index.ets")
                put("content", body)
            },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    put("filepath", "entry/Index.ets")
                    put("exists", true)
                }
            },
            createdAt = 100L,
            toolKind = ToolKind.EDIT,
            fileEdits = listOf(
                ToolEditTracker.FileEdit(
                    path = "entry/Index.ets",
                    additions = 0,
                    deletions = 0,
                    beforeText = body,
                    afterText = body,
                ),
            ),
        )

        val entry = toolChangeEntriesForItem(card).single()

        assertEquals(0, entry.additions)
        assertEquals(0, entry.deletions)
    }

    @Test
    fun `an incomplete zero zero write tracker falls back to content`() {
        val body = (1..15).joinToString("\n", postfix = "\n") { "line $it" }
        val card = editCard(
            path = "entry/Index.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/Index.ets")
                put("content", body)
            },
            rawOutput = null,
            createdAt = 100L,
            toolKind = ToolKind.EDIT,
            fileEdits = listOf(
                ToolEditTracker.FileEdit(
                    path = "entry/Index.ets",
                    additions = 0,
                    deletions = 0,
                ),
            ),
        )

        val entry = toolChangeEntriesForItem(card).single()

        assertEquals(15, entry.additions)
        assertEquals(0, entry.deletions)
    }

    @Test
    fun `trusted complete tracker text remains authoritative for counts`() {
        val before = "a\nb\nc\n"
        val after = "a\nB\nc\nd\n"
        val card = editCard(
            path = "entry/Index.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/Index.ets")
                put("content", "unrelated write fallback")
            },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    put("filepath", "entry/Index.ets")
                    put("exists", true)
                }
            },
            createdAt = 100L,
            fileEdits = listOf(
                ToolEditTracker.FileEdit(
                    path = "entry/Index.ets",
                    additions = 0,
                    deletions = 0,
                    beforeText = before,
                    afterText = after,
                ),
            ),
        )

        val entry = toolChangeEntriesForItem(card).single()

        assertEquals(2, entry.additions)
        assertEquals(1, entry.deletions)
    }

    @Test
    fun `a non-git session hides files that were fully undone`() {
        val cards = listOf(
            userCard("u1", "first"),
            editCard(
                "note1.md",
                buildJsonObject { put("filePath", "note1.md") },
                null,
                10L,
                id = "t1",
                fileEdits = listOf(tracked("note1.md", "aX7\n", "aX7\n111\n")),
            ),
            userCard("u2", "second"),
            editCard(
                "note5.md",
                buildJsonObject { put("filePath", "note5.md") },
                null,
                20L,
                id = "t2",
                fileEdits = listOf(tracked("note5.md", "t5rz6\n", "t5rz6\n555\n")),
            ),
        )
        val snapshots = mapOf(
            0 to TurnChangeSnapshot(
                listOf(change("note1.md", "aX7\n", "aX7\n111\n")),
                fromTools = true,
                undone = true,
            ),
            1 to TurnChangeSnapshot(
                listOf(change("note5.md", "t5rz6\n", "t5rz6\n555\n")),
                fromTools = true,
                undone = true,
            ),
        )

        val entries = liveSessionChangeEntries(
            cards,
            snapshots,
            basePath = null,
            readCurrentFile = { path ->
                when (path) {
                    "note1.md" -> ChangeFileSide(true, "aX7\n")
                    "note5.md" -> ChangeFileSide(true, "t5rz6\n")
                    else -> null
                }
            },
        )

        assertTrue(entries.isEmpty())
    }

    @Test
    fun `a non-git session keeps an earlier change after the latest turn is undone`() {
        val cards = listOf(
            userCard("u1", "first"),
            editCard(
                "note1.md",
                buildJsonObject { put("filePath", "note1.md") },
                null,
                10L,
                id = "t1",
                fileEdits = listOf(tracked("note1.md", "aX7\n", "aX7\n111\n")),
            ),
            userCard("u2", "second"),
            editCard(
                "note5.md",
                buildJsonObject { put("filePath", "note5.md") },
                null,
                20L,
                id = "t2",
                fileEdits = listOf(tracked("note5.md", "t5rz6\n", "t5rz6\n555\n")),
            ),
        )
        val snapshots = mapOf(
            0 to TurnChangeSnapshot(listOf(change("note1.md", "aX7\n", "aX7\n111\n")), fromTools = true),
            1 to TurnChangeSnapshot(
                listOf(change("note5.md", "t5rz6\n", "t5rz6\n555\n")),
                fromTools = true,
                undone = true,
            ),
        )

        val entries = liveSessionChangeEntries(
            cards,
            snapshots,
            basePath = null,
            readCurrentFile = { path ->
                when (path) {
                    "note1.md" -> ChangeFileSide(true, "aX7\n111\n")
                    "note5.md" -> ChangeFileSide(true, "t5rz6\n")
                    else -> null
                }
            },
        )

        assertEquals(listOf("note1.md"), entries.map { it.path })
        assertEquals("aX7\n111\n", entries.single().afterText)
        assertEquals(1, entries.single().additions)
    }

    @Test
    fun `a non-git session shows an edit made after undo`() {
        val cards = listOf(
            userCard("u1", "append"),
            editCard(
                "note5.md",
                buildJsonObject { put("filePath", "note5.md") },
                null,
                10L,
                fileEdits = listOf(tracked("note5.md", "t5rz6\n", "t5rz6\n555\n")),
            ),
        )
        val snapshots = mapOf(
            0 to TurnChangeSnapshot(
                listOf(change("note5.md", "t5rz6\n", "t5rz6\n555\n")),
                fromTools = true,
                undone = true,
            ),
        )

        val entries = liveSessionChangeEntries(
            cards,
            snapshots,
            basePath = null,
            readCurrentFile = { ChangeFileSide(true, "t5rz6\n777\n") },
        )

        assertEquals("t5rz6\n777\n", entries.single().afterText)
        assertEquals(1, entries.single().additions)
        assertEquals(0, entries.single().deletions)
    }

    @Test
    fun `a running turn leaves the previous turn in view`() {
        val cards = listOf(
            userCard("u1", "first"),
            editCard("note1.md", buildJsonObject { put("filePath", "note1.md") }, null, 10L, id = "t1"),
            userCard("u2", "second"),
            editCard("note2.md", buildJsonObject { put("filePath", "note2.md") }, null, 11L, id = "t2"),
        )

        val window = lastChangedTurnChangeEntries(cards, turnActive = true, turnChanges = emptyMap(), basePath = null)

        assertEquals(listOf("note1.md"), window.map { it.path })
    }

    @Test
    fun `a tracked edit carries complete before and after contents`() {
        val card = editCard(
            path = "note5.md",
            rawInput = buildJsonObject {
                put("filePath", "note5.md")
                put("oldString", "b8t")
                put("newString", "b8t\n11")
            },
            rawOutput = fileDiffOutput("note5.md", "@@ -1 +1,2 @@\n-b8t\n+b8t\n+11\n", 1, 1),
            createdAt = 100L,
            fileEdits = listOf(
                ToolEditTracker.FileEdit(
                    path = "note5.md",
                    additions = 1,
                    deletions = 1,
                    beforeText = "b8t\n",
                    afterText = "b8t\n11\n",
                ),
            ),
        )

        val entry = toolChangeEntries(listOf(card)).single()

        assertTrue(entry.hasFullSnapshot)
        assertEquals("b8t\n", entry.beforeText)
        assertEquals("b8t\n11\n", entry.afterText)
    }

    @Test
    fun `an old modified turn is rebuilt from the previous complete turn`() {
        val created = editCard(
            path = "note5.md",
            rawInput = buildJsonObject {
                put("filePath", "note5.md")
                put("content", "b8t\n")
            },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    put("filepath", "note5.md")
                    put("exists", false)
                }
            },
            createdAt = 10L,
            id = "tool-1",
        )
        val appended = editCard(
            path = "note5.md",
            rawInput = buildJsonObject {
                put("filePath", "note5.md")
                put("oldString", "b8t")
                put("newString", "b8t\n11")
            },
            rawOutput = fileDiffOutput("note5.md", "@@ -1 +1,2 @@\n-b8t\n+b8t\n+11\n", 1, 1),
            createdAt = 20L,
            id = "tool-2",
        )
        val cards = listOf(
            userCard("u1", "create note5"),
            created,
            userCard("u2", "append 11"),
            appended,
        )

        val turns = reconstructTurnChangeSnapshots(cards, basePath = null)
        val first = turns.getValue(0).single()
        val second = turns.getValue(1).single()

        assertTrue(first.hasFullSnapshot)
        assertNull(first.beforeText)
        assertEquals(false, first.beforeExists)
        assertEquals("b8t\n", first.afterText)
        assertTrue(second.hasFullSnapshot)
        assertEquals("b8t\n", second.beforeText)
        assertEquals("b8t\n11\n", second.afterText)
    }

    @Test
    fun `a stale before snapshot equal to after is rebuilt from the previous turn`() {
        val created = editCard(
            path = "1.md",
            rawInput = buildJsonObject {
                put("filePath", "1.md")
                put("content", "# 随机笔记\n")
            },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    put("filepath", "1.md")
                    put("exists", false)
                }
            },
            createdAt = 10L,
            id = "tool-1",
        )
        val overwritten = editCard(
            path = "1.md",
            rawInput = buildJsonObject {
                put("filePath", "1.md")
                put("content", "738192465\n")
            },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    put("filepath", "1.md")
                    put("exists", true)
                }
            },
            createdAt = 20L,
            id = "tool-2",
            fileEdits = listOf(
                ToolEditTracker.FileEdit(
                    path = "1.md",
                    additions = 0,
                    deletions = 0,
                    beforeText = "738192465\n",
                    afterText = "738192465\n",
                    beforeExists = true,
                    afterExists = true,
                ),
            ),
        )
        val cards = listOf(
            userCard("u1", "create 1.md"),
            created,
            userCard("u2", "overwrite 1.md"),
            overwritten,
        )

        val repaired = reconstructTurnChangeSnapshots(cards, basePath = null).getValue(1).single()

        assertTrue(repaired.hasFullSnapshot)
        assertEquals("# 随机笔记\n", repaired.beforeText)
        assertEquals("738192465\n", repaired.afterText)
        assertTrue(repaired.hasReversibleSides())
        assertFalse(repaired.hasIdenticalSides())
    }

    @Test
    fun `a self-equal persisted snapshot is replaced by the reconstructed sides`() {
        val created = editCard(
            path = "1.md",
            rawInput = buildJsonObject {
                put("filePath", "1.md")
                put("content", "# 随机笔记\n")
            },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    put("filepath", "1.md")
                    put("exists", false)
                }
            },
            createdAt = 10L,
            id = "tool-1",
        )
        val overwritten = editCard(
            path = "1.md",
            rawInput = buildJsonObject {
                put("filePath", "1.md")
                put("content", "738192465\n")
            },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    put("filepath", "1.md")
                    put("exists", true)
                }
            },
            createdAt = 20L,
            id = "tool-2",
            fileEdits = listOf(
                ToolEditTracker.FileEdit(
                    path = "1.md",
                    additions = 0,
                    deletions = 0,
                    beforeText = "738192465\n",
                    afterText = "738192465\n",
                    beforeExists = true,
                    afterExists = true,
                ),
            ),
        )
        val cards = listOf(
            userCard("u1", "create 1.md"),
            created,
            userCard("u2", "overwrite 1.md"),
            overwritten,
        )
        val stale = ChangeEntry(
            path = "1.md",
            status = ChangeStatus.MODIFIED,
            additions = 0,
            deletions = 0,
            beforeText = "738192465\n",
            afterText = "738192465\n",
            hasFullSnapshot = true,
            beforeExists = true,
            afterExists = true,
        )

        val merged = mergeReconstructedTurnChanges(
            existing = mapOf(1 to TurnChangeSnapshot(listOf(stale), fromTools = true)),
            reconstructed = reconstructTurnChangeSnapshots(cards, basePath = null),
            basePath = null,
        )
        val repaired = merged.getValue(1).changes.single()

        assertEquals("# 随机笔记\n", repaired.beforeText)
        assertEquals("738192465\n", repaired.afterText)
        assertEquals(1, repaired.additions)
        assertEquals(1, repaired.deletions)
    }

    @Test
    fun `a replayed whole-file write repairs a stale zero badge`() {
        val body = "first\nsecond\n"
        val written = editCard(
            path = "note5.md",
            rawInput = buildJsonObject {
                put("filePath", "note5.md")
                put("content", body)
            },
            rawOutput = buildJsonObject {
                putJsonObject("metadata") {
                    put("filepath", "note5.md")
                    put("exists", true)
                }
            },
            createdAt = 10L,
        )
        val cards = listOf(userCard("u1", "write note5"), written)
        val stale = ChangeEntry(
            path = "note5.md",
            status = ChangeStatus.MODIFIED,
            additions = 0,
            deletions = 0,
            beforeText = body,
            afterText = body,
            hasFullSnapshot = true,
        )

        val merged = mergeReconstructedTurnChanges(
            existing = mapOf(0 to TurnChangeSnapshot(listOf(stale), fromTools = true)),
            reconstructed = reconstructTurnChangeSnapshots(cards, basePath = null),
            basePath = null,
        )
        val repaired = merged.getValue(0).changes.single()

        assertEquals(2, repaired.additions)
        assertEquals(0, repaired.deletions)
    }

    @Test
    fun `a failed file tool is still collected from its tracker snapshot`() {
        val card = failedCard(
            path = "entry/Index.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/Index.ets")
                put("content", "intended body\n")
            },
            rawOutput = fileDiffOutput("entry/Index.ets", "@@ -1 +1 @@\n-a\n+b\n", 1, 1),
            fileEdits = listOf(
                ToolEditTracker.FileEdit(
                    path = "entry/Index.ets",
                    additions = 1,
                    deletions = 1,
                    beforeText = "a\n",
                    afterText = "b\n",
                    beforeExists = true,
                    afterExists = true,
                ),
            ),
        )

        val entry = toolChangeEntriesForItem(card).single()

        // The path cannot be silently omitted from a revert, and the sides come
        // from the tracker: neither the hunk nor the intended body is trusted.
        assertEquals("entry/Index.ets", entry.path)
        assertEquals("a\n", entry.beforeText)
        assertEquals("b\n", entry.afterText)
        assertTrue(entry.hasFullSnapshot)
    }

    @Test
    fun `a failed file tool without a snapshot exposes no writable side`() {
        val card = failedCard(
            path = "entry/Index.ets",
            rawInput = buildJsonObject {
                put("filePath", "entry/Index.ets")
                put("content", "intended body\n")
            },
            rawOutput = fileDiffOutput("entry/Index.ets", "@@ -1 +1 @@\n-a\n+b\n", 1, 1),
        )

        val entry = toolChangeEntriesForItem(card).single()

        assertEquals("entry/Index.ets", entry.path)
        assertNull(entry.beforeText)
        assertNull(entry.afterText)
        assertFalse(entry.hasReversibleSides())
        assertFalse(entry.hasFullSnapshot)
        // Nothing proves what the failed call left on disk, so its counts stay
        // unknown instead of reporting the intended diff.
        assertEquals(-1, entry.additions)
        assertEquals(-1, entry.deletions)
    }

    @Test
    fun `tool kind identifies edits without degrading rebuilds or read-only tools`() {
        val edit = genericTool("custom_edit", ToolKind.EDIT)
        assertTrue(edit.isFileEdit())
        listOf("task", "read", "bash").forEach { name ->
            assertFalse(name, genericTool(name, ToolKind.EDIT).isFileEdit())
        }

        val current = ConversationItem.Assistant.ToolItem.FileMutation(
            native = edit.native,
            createdAt = edit.createdAt,
        )
        val merged = mergeConversationToolItem(current, genericTool("custom_edit", kind = null))

        assertTrue(merged is ConversationItem.Assistant.ToolItem.FileMutation)
        assertEquals(ToolKind.EDIT, merged.native.kind)
    }

    @Test
    fun `an ide mcp create that overwrites an existing file is not reported as added`() {
        val card = editCard(
            path = "entry/Index.ets",
            rawInput = buildJsonObject {
                put("pathInProject", "entry/Index.ets")
                put("text", "replaced\n")
                put("overwrite", true)
            },
            rawOutput = null,
            createdAt = 100L,
            toolName = "ide_create_new_file",
        )

        val entry = toolChangeEntries(listOf(card)).single()

        assertEquals(ChangeStatus.MODIFIED, entry.status)
    }

    @Test
    fun `a regex replacement never rebuilds the after side`() {
        val cards = listOf(
            userCard("u1", "create"),
            editCard(
                path = "note.md",
                rawInput = buildJsonObject {
                    put("filePath", "note.md")
                    put("content", "a.*\n")
                },
                rawOutput = buildJsonObject {
                    putJsonObject("metadata") {
                        put("filepath", "note.md")
                        put("exists", false)
                    }
                },
                createdAt = 10L,
                id = "tool-1",
            ),
            userCard("u2", "regex replace"),
            editCard(
                path = "note.md",
                rawInput = buildJsonObject {
                    put("pathInProject", "note.md")
                    put("oldText", "a.*")
                    put("newText", "b")
                    put("regex", true)
                },
                rawOutput = null,
                createdAt = 20L,
                id = "tool-2",
                toolName = "ide_replace_text_in_file",
            ),
        )

        val entry = reconstructTurnChangeSnapshots(cards, basePath = null).getValue(1).single()

        assertNull(entry.afterText)
        assertFalse(entry.hasFullSnapshot)
    }

    @Test
    fun `an ide mcp replace replaces every occurrence by default`() {
        val cards = listOf(
            userCard("u1", "create"),
            editCard(
                path = "note.md",
                rawInput = buildJsonObject {
                    put("filePath", "note.md")
                    put("content", "x\nx\n")
                },
                rawOutput = buildJsonObject {
                    putJsonObject("metadata") {
                        put("filepath", "note.md")
                        put("exists", false)
                    }
                },
                createdAt = 10L,
                id = "tool-1",
            ),
            userCard("u2", "replace all"),
            editCard(
                path = "note.md",
                rawInput = buildJsonObject {
                    put("pathInProject", "note.md")
                    put("oldText", "x")
                    put("newText", "y")
                },
                rawOutput = null,
                createdAt = 20L,
                id = "tool-2",
                toolName = "ide_replace_text_in_file",
            ),
        )

        val entry = reconstructTurnChangeSnapshots(cards, basePath = null).getValue(1).single()

        assertEquals("y\ny\n", entry.afterText)
    }

    private fun userCard(id: String, text: String) = ConversationItem.user(id = id, text = text)

    private fun change(path: String, before: String, after: String) = ChangeEntry(
        path = path,
        status = ChangeStatus.MODIFIED,
        additions = 1,
        deletions = 0,
        beforeText = before,
        afterText = after,
        hasFullSnapshot = true,
    )

    private fun tracked(path: String, before: String, after: String) = ToolEditTracker.FileEdit(
        path = path,
        additions = 1,
        deletions = 0,
        beforeText = before,
        afterText = after,
    )

    private fun JsonArrayBuilder.addFile(path: String, type: String, additions: Int, deletions: Int) {
        add(
            buildJsonObject {
                put("filePath", path)
                put("type", type)
                put("additions", additions)
                put("deletions", deletions)
            },
        )
    }

    private fun fileDiffOutput(path: String, patch: String, additions: Int, deletions: Int) = buildJsonObject {
        putJsonObject("metadata") {
            putJsonObject("filediff") {
                put("file", path)
                put("patch", patch)
                put("additions", additions)
                put("deletions", deletions)
            }
        }
    }

    private fun fullPatch(before: String, after: String): String {
        val oldLines = before.removeSuffix("\n").takeIf { it.isNotEmpty() }?.split("\n").orEmpty()
        val newLines = after.removeSuffix("\n").takeIf { it.isNotEmpty() }?.split("\n").orEmpty()
        return buildString {
            append("@@ -1,${oldLines.size} +1,${newLines.size} @@\n")
            oldLines.forEach { append('-').append(it).append('\n') }
            newLines.forEach { append('+').append(it).append('\n') }
        }
    }

    private fun editCard(
        path: String,
        rawInput: JsonObject,
        rawOutput: JsonObject?,
        createdAt: Long,
        id: String = "tool-1",
        toolKind: ToolKind = ToolKind.EDIT,
        toolName: String = if ("content" in rawInput || "text" in rawInput ||
            "file_text" in rawInput
        ) {
            "write"
        } else {
            "edit"
        },
        fileEdits: List<ToolEditTracker.FileEdit> = emptyList(),
    ) = ConversationItem.Assistant.ToolItem.FileMutation(
        native = SessionUpdate.ToolCall(
            toolCallId = ToolCallId(id),
            title = path,
            kind = toolKind,
            locations = listOf(ToolCallLocation(path = path)),
            rawInput = rawInput,
            rawOutput = rawOutput,
            _meta = JsonObject(mapOf("toolName" to JsonPrimitive(toolName))),
        ),
        createdAt = createdAt,
    ).apply { setFileEdits(fileEdits) }

    private fun failedCard(
        path: String,
        rawInput: JsonObject,
        rawOutput: JsonObject?,
        fileEdits: List<ToolEditTracker.FileEdit> = emptyList(),
    ) = ConversationItem.Assistant.ToolItem.FileMutation(
        native = SessionUpdate.ToolCall(
            toolCallId = ToolCallId("tool-failed"),
            title = path,
            kind = ToolKind.EDIT,
            status = ToolCallStatus.FAILED,
            locations = listOf(ToolCallLocation(path = path)),
            rawInput = rawInput,
            rawOutput = rawOutput,
            _meta = JsonObject(mapOf("toolName" to JsonPrimitive("edit"))),
        ),
        createdAt = 100L,
    ).apply { setFileEdits(fileEdits) }

    private fun genericTool(name: String, kind: ToolKind?) = ConversationItem.Assistant.ToolItem.Generic(
        native = SessionUpdate.ToolCall(
            toolCallId = ToolCallId("tool-$name"),
            title = name,
            kind = kind,
            status = ToolCallStatus.COMPLETED,
            _meta = JsonObject(mapOf("toolName" to JsonPrimitive(name))),
        ),
        createdAt = 100L,
    )
}
