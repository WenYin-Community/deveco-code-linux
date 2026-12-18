package org.deveco.code.session.panel

import org.deveco.code.util.MAX_TEXT_FILE_BYTES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/** Pure preflight rules for card/edit write-back. */
internal class TurnChangeWritePlanTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `all files on the leave side produce writes with real backups`() {
        val path = tmp.newFile("a.txt").toPath()
        Files.writeString(path, "after")
        val target = TurnChangeTarget(
            displayPath = "a.txt",
            path = path,
            leave = ChangeFileSide(true, "after"),
            target = ChangeFileSide(true, "before"),
        )

        val plan = planTurnChangeWrites(listOf(target)) { ChangeFileSide(true, "after") }

        val write = (plan as TurnChangeWritePlan.Apply).writes.single()
        assertEquals(ChangeFileSide(true, "after"), write.backup)
        assertEquals(ChangeFileSide(true, "before"), write.target)
    }

    @Test
    fun `all files already at the target side are an idempotent no-op`() {
        val target = TurnChangeTarget(
            displayPath = "a.txt",
            path = tmp.root.toPath().resolve("a.txt"),
            leave = ChangeFileSide(true, "after"),
            target = ChangeFileSide(true, "before"),
        )

        assertEquals(
            TurnChangeWritePlan.NoOp,
            planTurnChangeWrites(listOf(target)) { ChangeFileSide(true, "before") },
        )
    }

    @Test
    fun `mixed leave and target sides are rejected without partial writes`() {
        val targets = listOf(
            target("a.txt", ChangeFileSide(true, "a-after"), ChangeFileSide(true, "a-before")),
            target("b.txt", ChangeFileSide(true, "b-after"), ChangeFileSide(true, "b-before")),
        )

        val plan = planTurnChangeWrites(targets) { path ->
            when (path.fileName.toString()) {
                "a.txt" -> ChangeFileSide(true, "a-after")
                else -> ChangeFileSide(true, "b-before")
            }
        }

        val reject = plan as TurnChangeWritePlan.Reject
        assertEquals(TurnChangeRejectReason.MIXED_STATE, reject.reason)
        assertEquals(listOf("a.txt", "b.txt"), reject.paths)
    }

    @Test
    fun `content outside both expected sides is a conflict`() {
        val plan = planTurnChangeWrites(
            listOf(target("a.txt", ChangeFileSide(true, "after"), ChangeFileSide(true, "before"))),
        ) { ChangeFileSide(true, "manual") }

        val reject = plan as TurnChangeWritePlan.Reject
        assertEquals(TurnChangeRejectReason.CONFLICT, reject.reason)
        assertEquals(listOf("a.txt"), reject.paths)
    }

    @Test
    fun `the same path with different sides is rejected as a duplicate`() {
        val path = tmp.root.toPath().resolve("a.txt")
        val targets = listOf(
            TurnChangeTarget("a.txt", path, ChangeFileSide(true, "one"), ChangeFileSide(true, "zero")),
            TurnChangeTarget("a.txt", path, ChangeFileSide(true, "two"), ChangeFileSide(true, "one")),
        )

        val reject = planTurnChangeWrites(targets) { ChangeFileSide(true, "one") } as TurnChangeWritePlan.Reject
        assertEquals(TurnChangeRejectReason.DUPLICATE_PATH, reject.reason)
    }

    @Test
    fun `empty existing file is distinct from a missing file`() {
        val missing = tmp.root.toPath().resolve("missing.txt")
        val empty = tmp.newFile("empty.txt").toPath()

        assertEquals(ChangeFileSide(false, null), readTurnChangeFile(missing))
        assertEquals(ChangeFileSide(true, ""), readTurnChangeFile(empty))
    }

    @Test
    fun `utf8 bom does not make the content differ from a tool snapshot`() {
        val path = tmp.newFile("bom.txt").toPath()
        Files.write(path, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "xx".toByteArray())

        assertEquals(ChangeFileSide(true, "\uFEFFxx"), readTurnChangeFile(path))
    }

    @Test
    fun `bom difference alone still allows the planned write`() {
        val path = tmp.newFile("bom-current.txt").toPath()
        Files.write(path, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "after".toByteArray())
        val target = TurnChangeTarget(
            displayPath = "bom-current.txt",
            path = path,
            leave = ChangeFileSide(true, "after"),
            target = ChangeFileSide(true, "before"),
        )

        assertTrue(planTurnChangeWrites(listOf(target)) { readTurnChangeFile(path) } is TurnChangeWritePlan.Apply)
    }

    @Test
    fun `crlf file matches lf snapshot sides and keeps the real backup`() {
        val path = tmp.newFile("crlf.txt").toPath()
        Files.writeString(path, "after\r\nline\r\n")
        assertEquals(ChangeFileSide(true, "after\r\nline\r\n"), readTurnChangeFile(path))
        val target = TurnChangeTarget(
            displayPath = "crlf.txt",
            path = path,
            leave = ChangeFileSide(true, "after\nline\n"),
            target = ChangeFileSide(true, "before\n"),
        )

        val plan = planTurnChangeWrites(listOf(target)) { readTurnChangeFile(path) }

        assertTrue(plan is TurnChangeWritePlan.Apply)
        val write = (plan as TurnChangeWritePlan.Apply).writes.single()
        assertEquals(ChangeFileSide(true, "after\r\nline\r\n"), write.backup)
        assertEquals(ChangeFileSide(true, "before\n"), write.target)
    }

    @Test
    fun `crlf current file already at the lf target side is a no-op`() {
        val path = tmp.newFile("crlf-target.txt").toPath()
        Files.writeString(path, "before\r\n")
        assertEquals(ChangeFileSide(true, "before\r\n"), readTurnChangeFile(path))
        val target = TurnChangeTarget(
            displayPath = "crlf-target.txt",
            path = path,
            leave = ChangeFileSide(true, "after\n"),
            target = ChangeFileSide(true, "before\n"),
        )

        assertEquals(
            TurnChangeWritePlan.NoOp,
            planTurnChangeWrites(listOf(target)) { readTurnChangeFile(path) },
        )
    }

    @Test
    fun `binary and malformed utf8 files cannot be written back`() {
        val nul = tmp.newFile("nul.txt").toPath()
        Files.write(nul, byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte()))
        val malformed = tmp.newFile("bad.txt").toPath()
        Files.write(malformed, byteArrayOf(0xC3.toByte(), 0x28))

        assertNull(readTurnChangeFile(nul))
        assertNull(readTurnChangeFile(malformed))
    }

    @Test
    fun `paths outside the worktree are rejected`() {
        val base = tmp.newFolder("project").toPath()
        val inside = base.resolve("src/A.kt")
        Files.createDirectories(inside.parent)
        Files.writeString(inside, "class A")

        assertEquals(inside, resolveTurnChangePath(base.toString(), "src/../src/A.kt"))
        assertEquals(inside, resolveTurnChangePath(base.toString(), inside.toString()))
        assertNull(resolveTurnChangePath(base.toString(), "../outside.txt"))
        assertNull(resolveTurnChangePath(null, inside.toString()))
    }

    @Test
    fun `oversized text is not treated as a reversible snapshot`() {
        val path = tmp.newFile("large.txt").toPath()
        Files.write(path, ByteArray((MAX_TEXT_FILE_BYTES + 1).toInt()) { 'a'.code.toByte() })

        assertNull(readTurnChangeFile(path))
    }

    private fun target(path: String, leave: ChangeFileSide, target: ChangeFileSide) =
        TurnChangeTarget(path, tmp.root.toPath().resolve(path), leave, target)
}
