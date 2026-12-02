package org.deveco.code.util

import org.junit.Assert.assertEquals
import org.junit.Test

internal class PathExtensionsTest {
    @Test
    fun `file name extraction handles both path separators`() {
        assertEquals("Main.kt", fileNameFromPath("/project/src/Main.kt"))
        assertEquals("Main.kt", fileNameFromPath("""C:\project\src\Main.kt"""))
        assertEquals("Main.kt", fileNameFromPath("""C:\project/src\Main.kt"""))
    }
}
