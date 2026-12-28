package org.deveco.code.session

import org.deveco.code.session.ledger.MessageRestoreDisposition
import org.deveco.code.session.ledger.MessageRestoreItem
import org.deveco.code.session.ledger.MessageRestorePlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

internal class EditPromptRestorePreviewTest {
    private val base = Path.of("workspace-root").toAbsolutePath().normalize()

    @Test
    fun `empty plan needs no confirmation`() {
        val preview = preview(plan())

        assertEquals(EditPromptRestoreKind.NONE, preview.kind)
        assertFalse(preview.requiresConfirmation)
        assertTrue(preview.files.isEmpty())
    }

    @Test
    fun `unchanged outputs need no confirmation`() {
        val preview = preview(plan(item("src/Main.ets", MessageRestoreDisposition.UNCHANGED)))

        assertEquals(EditPromptRestoreKind.NONE, preview.kind)
        assertTrue(preview.files.isEmpty())
    }

    @Test
    fun `restorable changes list relative deduplicated paths`() {
        val preview = preview(
            plan(
                item("src/Main.ets", MessageRestoreDisposition.RESTORE),
                item("src/Main.ets", MessageRestoreDisposition.DELETE),
                item(base.resolve("src/Other.ets").toString(), MessageRestoreDisposition.RECREATE),
            ),
        )

        assertEquals(EditPromptRestoreKind.RESTORE, preview.kind)
        assertTrue(preview.requiresConfirmation)
        assertEquals(listOf("src/Main.ets", "src/Other.ets"), preview.files)
    }

    @Test
    fun `keep current marks every changed output as blocked`() {
        val preview = preview(
            plan(
                item("src/Main.ets", MessageRestoreDisposition.RESTORE),
                item("src/Conflict.ets", MessageRestoreDisposition.KEEP_CURRENT),
            ),
        )

        assertEquals(EditPromptRestoreKind.BLOCKED, preview.kind)
        assertEquals(listOf("src/Main.ets", "src/Conflict.ets"), preview.files)
    }

    @Test
    fun `unsupported output is blocked`() {
        val preview = preview(plan(item("src/Main.ets", MessageRestoreDisposition.UNSUPPORTED)))

        assertEquals(EditPromptRestoreKind.BLOCKED, preview.kind)
        assertEquals(listOf("src/Main.ets"), preview.files)
    }

    @Test
    fun `unsaved output is blocked and not duplicated`() {
        val preview = preview(
            plan(item("src/Main.ets", MessageRestoreDisposition.RESTORE)),
            unsavedPaths = listOf(base.resolve("src/Main.ets").toString(), "src/Extra.ets"),
        )

        assertEquals(EditPromptRestoreKind.BLOCKED, preview.kind)
        assertEquals(listOf("src/Main.ets", "src/Extra.ets"), preview.files)
    }

    @Test
    fun `unavailable plan is blocked without a file list`() {
        val preview = buildEditPromptRestorePreview(
            sourceServerId = SOURCE_ID,
            plan = null,
            unsavedPaths = emptyList(),
            workingDirectory = base,
        )

        assertEquals(EditPromptRestoreKind.BLOCKED, preview.kind)
        assertTrue(preview.files.isEmpty())
    }

    private fun preview(
        plan: MessageRestorePlan,
        unsavedPaths: Collection<String> = emptyList(),
    ): EditPromptRestorePreview = buildEditPromptRestorePreview(
        sourceServerId = SOURCE_ID,
        plan = plan,
        unsavedPaths = unsavedPaths,
        workingDirectory = base,
    )

    private fun item(pathRaw: String, disposition: MessageRestoreDisposition) = MessageRestoreItem(pathRaw, disposition)

    private fun plan(vararg items: MessageRestoreItem): MessageRestorePlan = MessageRestorePlan(
        parentBranchId = "main",
        messageId = SOURCE_ID,
        forkSequence = 1L,
        actions = emptyList(),
        items = items.toList(),
    )

    private companion object {
        const val SOURCE_ID = "msg_edit_source"
    }
}
