package org.deveco.code.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

/**
 * Integration-style tests for the testable core [VersionInheritance.runOnce]:
 * full migration with marker, marker-based idempotence, the target-non-empty
 * guard, and the no-source / unknown-version fail-safes.
 */
class InheritanceRunOnceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val vendor: Path by lazy { tmp.newFolder("Huawei").toPath() }
    private val target: Path by lazy { tmp.newFolder("target").toPath().resolve("deveco-code").resolve("v1") }

    private fun oldStorage(version: String): Path =
        vendor.resolve("DevEcoStudio$version").resolve("deveco-code").resolve("v1")

    private fun createOldRoot(version: String, sessions: Int, lastUpdated: Long, dbName: String = "deveco-stable.db") {
        val storage = oldStorage(version)
        val dataDir = storage.resolve("data")
        Files.createDirectories(dataDir)
        DriverManager.getConnection("jdbc:sqlite:${dataDir.resolve(dbName).toUri()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE session (id TEXT PRIMARY KEY, time_updated INTEGER)")
                repeat(sessions) {
                    statement.executeUpdate("INSERT INTO session (id, time_updated) VALUES ('ses_$it', $lastUpdated)")
                }
            }
        }
        Files.write(dataDir.resolve("auth.json"), "{}".toByteArray())
        Files.createDirectories(storage.resolve("config"))
        Files.write(storage.resolve("config").resolve("deveco.jsonc"), "{}".toByteArray())
        Files.createDirectories(storage.resolve("state"))
        Files.write(storage.resolve("state").resolve("kv.json"), "{}".toByteArray())
    }

    private fun runOnce(systemVersion: String): InheritanceMarker.State? =
        VersionInheritance.runOnce(target, vendor.resolve("DevEcoStudio$systemVersion"))

    @Test
    fun migratesNewestOlderRootAndWritesMarker() {
        // Version-forward policy: 26.0 (newest version with data) wins even
        // though the 6.1 root carries the fresher, richer history.
        val now = System.currentTimeMillis()
        createOldRoot("6.1", sessions = 40, lastUpdated = now - 1_000)
        createOldRoot("26.0", sessions = 2, lastUpdated = now - 100_000)

        val state = runOnce("26.1.1")

        assertEquals("migrated", state?.status)
        assertEquals("26.0", state?.fromVersion)
        assertEquals(2L, state?.sessions)
        assertEquals("26.1.1", state?.toVersion)
        assertTrue(Files.isRegularFile(target.resolve("data/deveco-stable.db")))
        assertTrue(Files.isRegularFile(target.resolve("data/auth.json")))
        assertTrue(Files.isRegularFile(target.resolve("config/deveco.jsonc")))
        assertTrue(Files.isRegularFile(target.resolve("state/kv.json")))
        assertTrue(Files.isRegularFile(target.resolve("state/ide-version-inheritance.json")))
    }

    @Test
    fun secondRunSettlesFromMarker() {
        createOldRoot("6.1", sessions = 5, lastUpdated = System.currentTimeMillis() - 1_000)
        val first = runOnce("26.1.1")

        val second = runOnce("26.1.1")

        assertEquals(first, second)
    }

    @Test
    fun skipsWhenTargetAlreadyCarriesSessions() {
        createOldRoot("6.1", sessions = 5, lastUpdated = System.currentTimeMillis() - 1_000)
        Files.createDirectories(target.resolve("data"))
        DriverManager.getConnection(
            "jdbc:sqlite:${target.resolve("data/deveco-stable.db").toUri()}",
        ).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE session (id TEXT PRIMARY KEY, time_updated INTEGER)")
                statement.executeUpdate("INSERT INTO session (id, time_updated) VALUES ('ses_new', 1000)")
            }
        }

        val state = runOnce("26.1.1")

        assertEquals("skipped-nonempty", state?.status)
        // Nothing was copied over the live target data.
        assertFalse(Files.exists(target.resolve("data/auth.json")))
    }

    @Test
    fun noOlderRootsYieldsNoopMarker() {
        val state = runOnce("26.2")

        assertEquals("noop", state?.status)
        assertTrue(Files.isRegularFile(target.resolve("state/ide-version-inheritance.json")))
    }

    @Test
    fun unknownSystemPathFailsSafeToNoop() {
        createOldRoot("6.1", sessions = 5, lastUpdated = System.currentTimeMillis() - 1_000)

        val state = VersionInheritance.runOnce(target, vendor.resolve("Huawei"))

        assertEquals("noop", state?.status)
    }
}
