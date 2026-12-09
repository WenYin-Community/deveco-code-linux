package org.deveco.code.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.sql.DriverManager

/**
 * Unit tests for [InheritanceSources]: the strictly-older candidate rule,
 * fall-through of data-less roots, version-forward winner selection (newest
 * version with data; activity only breaks ties) and the login-only fallback.
 */
class InheritanceSourcesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val vendor: Path by lazy { tmp.newFolder("Huawei").toPath() }

    private fun storage(version: String): Path =
        vendor.resolve("DevEcoStudio$version").resolve("deveco-code").resolve("v1")

    private fun createSessionDb(version: String, sessions: Int, lastUpdated: Long, name: String = "deveco-stable.db") {
        val dataDir = storage(version).resolve("data")
        Files.createDirectories(dataDir)
        DriverManager.getConnection("jdbc:sqlite:${dataDir.resolve(name).toUri()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE session (id TEXT PRIMARY KEY, time_updated INTEGER)")
                repeat(sessions) {
                    statement.executeUpdate("INSERT INTO session (id, time_updated) VALUES ('ses_$it', $lastUpdated)")
                }
            }
        }
    }

    private fun writeAuth(version: String, mtime: Long) {
        val file = storage(version).resolve("data").resolve("auth.json")
        Files.createDirectories(file.parent)
        Files.write(file, "{}".toByteArray())
        Files.setLastModifiedTime(file, FileTime.fromMillis(mtime))
    }

    @Test
    fun strictlyOlderRuleExcludesNewerAndEqualRoots() {
        createSessionDb("26.2", 5, 1000)
        createSessionDb("27.0", 5, 1000)
        createSessionDb("26.1.1", 5, 1000)
        createSessionDb("26.1.0", 5, 1000)

        val selection = InheritanceSources(vendor, "26.1.1").select()

        assertEquals(listOf("26.1.0"), selection.allCandidates.map { it.version })
        assertEquals("26.1.0", selection.winner?.version)
        assertTrue(selection.runnersUp.isEmpty())
    }

    @Test
    fun newestVersionWinsOverFresherActivity() {
        // Rollback user: tried 26.0, went back to 6.1 — the 6.1 dir holds the
        // fresher, richer history, but the agreed policy is version-forward
        // lookup: 26.0 wins and 6.1 stays disclosed as a runner-up.
        val now = System.currentTimeMillis()
        createSessionDb("26.0", sessions = 2, lastUpdated = now - 100_000)
        createSessionDb("6.1", sessions = 40, lastUpdated = now - 1_000)

        val selection = InheritanceSources(vendor, "26.2").select()

        assertEquals("26.0", selection.winner?.version)
        assertEquals(listOf("6.1"), selection.runnersUp.map { it.version })
    }

    @Test
    fun datalessRootsFallThrough() {
        Files.createDirectories(vendor.resolve("DevEcoStudio26.1.0"))
        createSessionDb("26.0", 3, 5000)

        val selection = InheritanceSources(vendor, "26.1.1").select()

        assertEquals("26.0", selection.winner?.version)
        assertFalse(selection.loginOnly)
    }

    @Test
    fun v1StorageJsonCountsAsSessions() {
        val sessionDir = storage("6.1").resolve("data").resolve("storage").resolve("session").resolve("proj")
        Files.createDirectories(sessionDir)
        Files.write(sessionDir.resolve("ses_1.json"), "{}".toByteArray())
        Files.write(sessionDir.resolve("ses_2.json"), "{}".toByteArray())

        val selection = InheritanceSources(vendor, "26.0").select()

        assertEquals(2L, selection.winner?.sessions)
    }

    @Test
    fun loginOnlyFallbackPicksNewestVersionRoot() {
        writeAuth("26.0", mtime = 100)
        writeAuth("6.1", mtime = 900)

        val selection = InheritanceSources(vendor, "26.2").select()

        assertTrue(selection.loginOnly)
        assertEquals("26.0", selection.winner?.version)
        assertEquals(0L, selection.winner?.sessions)
    }

    @Test
    fun noCandidatesWhenOnlyCurrentVersionHasData() {
        createSessionDb("26.2", 5, 1000)

        val selection = InheritanceSources(vendor, "26.2").select()

        assertFalse(selection.hasCandidate)
        assertNull(selection.winner)
    }

    @Test
    fun nonStableChannelDbsNeverWinSelection() {
        // Distribution has always been stable-channel: sessions in another
        // channel-tagged DB are a dev/test lineage, never a source — even
        // when that root is the NEWEST version with data.
        createSessionDb("26.0", sessions = 5, lastUpdated = 1000, name = "deveco.db")
        createSessionDb("6.1", sessions = 2, lastUpdated = 900, name = "deveco-stable.db")

        val selection = InheritanceSources(vendor, "26.2").select()

        assertEquals("6.1", selection.winner?.version)
        assertEquals(listOf("6.1"), selection.allCandidates.map { it.version })
    }

    @Test
    fun noCandidatesWhenOnlyNonStableDbsExist() {
        createSessionDb("26.0", sessions = 5, lastUpdated = 1000, name = "deveco.db")

        val selection = InheritanceSources(vendor, "26.2").select()

        assertFalse(selection.hasCandidate)
    }

    @Test
    fun versionOrderingIsNumericAndPrefixAware() {
        assertTrue(InheritanceSources.isStrictlyOlder("6.1", "26.0"))
        assertTrue(InheritanceSources.isStrictlyOlder("26.1", "26.1.0"))
        assertTrue(InheritanceSources.isStrictlyOlder("26.1.0", "26.1.1"))
        assertTrue(InheritanceSources.isStrictlyOlder("26.1.1", "26.2"))
        assertFalse(InheritanceSources.isStrictlyOlder("26.1.1", "26.1.1"))
        assertFalse(InheritanceSources.isStrictlyOlder("26.2", "26.1.1"))
        assertFalse(InheritanceSources.isStrictlyOlder("beta", "26.0"))
    }
}
