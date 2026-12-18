package org.deveco.code.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/**
 * Unit tests for [InheritanceMarker]: round trips, absent marker and
 * corruption self-healing.
 */
class InheritanceMarkerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun marker(): InheritanceMarker =
        InheritanceMarker(tmp.root.toPath().resolve("state").resolve("ide-version-inheritance.json"))

    @Test
    fun absentMarkerReadsAsNull() {
        assertNull(marker().read())
    }

    @Test
    fun writeReadRoundTrip() {
        val store = marker()
        val state = InheritanceMarker.State(
            status = "migrated",
            fromVersion = "6.1",
            toVersion = "26.1.1",
            sourceRoot = "C:\\old",
            sessions = 40,
            loginOnly = false,
            at = 1234567890,
        )

        store.write(state)

        assertEquals(state, store.read())
        assertTrue(Files.isRegularFile(tmp.root.toPath().resolve("state").resolve("ide-version-inheritance.json")))
    }

    @Test
    fun corruptedMarkerReadsAsNull() {
        val file: Path = tmp.root.toPath().resolve("state").resolve("ide-version-inheritance.json")
        Files.createDirectories(file.parent)
        Files.writeString(file, "{ not json")

        assertNull(marker().read())
    }

    @Test
    fun rewriteIsAtomicReplace() {
        val store = marker()
        store.write(InheritanceMarker.State("noop"))
        store.write(InheritanceMarker.State("migrated", fromVersion = "6.1"))

        assertEquals("migrated", store.read()?.status)
    }
}
