package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.nio.file.Path

class AttentionLogTest {

    @Test
    fun `short path keeps only the last segment`() {
        assertEquals("proj", shortPath(Path.of("root", "proj").toString()))
    }

    @Test
    fun `short path never returns the parent segments`() {
        val path = Path.of("home", "user", "secret-project").toString()
        assertFalse(shortPath(path).contains("user"))
    }

    @Test
    fun `short path handles null and blank`() {
        assertEquals("none", shortPath(null))
        assertEquals("none", shortPath("   "))
    }
}
