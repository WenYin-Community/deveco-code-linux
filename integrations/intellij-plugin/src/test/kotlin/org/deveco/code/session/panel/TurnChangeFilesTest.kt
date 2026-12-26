package org.deveco.code.session.panel

import org.deveco.code.util.MAX_TEXT_FILE_BYTES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

internal class TurnChangeFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `empty existing file is distinct from a missing file`() {
        val missing = tmp.root.toPath().resolve("missing.txt")
        val empty = tmp.newFile("empty.txt").toPath()

        assertEquals(ChangeFileSide(false, null), readTurnChangeFile(missing))
        assertEquals(ChangeFileSide(true, ""), readTurnChangeFile(empty))
    }

    @Test
    fun `utf8 bom is preserved when reading file contents`() {
        val path = tmp.newFile("bom.txt").toPath()
        Files.write(path, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "xx".toByteArray())

        assertEquals(ChangeFileSide(true, "\uFEFFxx"), readTurnChangeFile(path))
    }

    @Test
    fun `crlf file content is preserved`() {
        val path = tmp.newFile("crlf.txt").toPath()
        Files.writeString(path, "after\r\nline\r\n")

        assertEquals(ChangeFileSide(true, "after\r\nline\r\n"), readTurnChangeFile(path))
    }

    @Test
    fun `binary and malformed utf8 files cannot be represented`() {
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
}
