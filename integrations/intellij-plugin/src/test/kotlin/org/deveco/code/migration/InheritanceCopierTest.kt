package org.deveco.code.migration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager

/**
 * Unit tests for [InheritanceCopier]: the copy list (user data in,
 * regenerables out), channel-tagged DB normalization, staged validation,
 * login-only mode and abort cleanliness.
 */
class InheritanceCopierTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val source: Path by lazy { tmp.newFolder("source").toPath() }
    private val target: Path by lazy { tmp.newFolder("target").toPath() }

    private fun write(rel: String, content: String) {
        val file = source.resolve(rel)
        Files.createDirectories(file.parent)
        Files.write(file, content.toByteArray())
    }

    private fun createDb(rel: String, sessions: Int) {
        val file = source.resolve(rel)
        Files.createDirectories(file.parent)
        DriverManager.getConnection("jdbc:sqlite:${file.toUri()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE session (id TEXT PRIMARY KEY, time_updated INTEGER)")
                repeat(sessions) {
                    statement.executeUpdate("INSERT INTO session (id, time_updated) VALUES ('ses_$it', 1000)")
                }
            }
        }
    }

    private fun populate(dbName: String = "deveco-stable.db", sessions: Int = 3) {
        createDb("data/$dbName", sessions)
        write("data/auth.json", "{}")
        write("data/mcp-auth.json", "{}")
        write("data/trusted-paths.json", "{}")
        write("data/plans/ses_1/plan.md", "plan")
        write("data/snapshot/global/objects/ab", "obj")
        write("data/skills/.version", "1")
        write("data/log/deveco.log", "log")
        write("config/deveco.jsonc", "{}")
        write("config/token.dek", "dek")
        write("config/token.enc", "enc")
        write("config/commands/auto-skill.md", "cmd")
        write("config/node_modules/pkg/index.js", "junk")
        write("state/kv.json", "{}")
        write("state/product-agreement.json", "{}")
        write("state/improvement-consent.json", "{}")
        write("state/improvement-consent.pending.json", "{}")
        write("state/plugin/global/models.json", "{}")
        write("state/locks/abc.lock/meta.json", "{}")
    }

    private fun copier(
        dbName: String? = "deveco-stable.db",
        expectSessions: Long = 3,
        loginOnly: Boolean = false,
        abort: () -> Boolean = { false },
    ) = InheritanceCopier(
        sourceRoot = source,
        targetRoot = target,
        sourceDbFile = dbName?.let { source.resolve("data/$it") },
        expectSessions = expectSessions,
        loginOnly = loginOnly,
        abortCheck = abort,
        deadlineMs = System.currentTimeMillis() + 60_000,
    )

    @Test
    fun copiesUserDataAndSkipsRegenerables() {
        populate()

        copier().run()

        assertTrue(Files.isRegularFile(target.resolve("data/deveco-stable.db")))
        assertTrue(Files.isRegularFile(target.resolve("data/auth.json")))
        assertTrue(Files.isRegularFile(target.resolve("data/plans/ses_1/plan.md")))
        assertTrue(Files.isRegularFile(target.resolve("data/snapshot/global/objects/ab")))
        assertTrue(Files.isRegularFile(target.resolve("config/deveco.jsonc")))
        assertTrue(Files.isRegularFile(target.resolve("config/token.dek")))
        assertTrue(Files.isRegularFile(target.resolve("config/commands/auto-skill.md")))
        assertTrue(Files.isRegularFile(target.resolve("state/kv.json")))
        assertTrue(Files.isRegularFile(target.resolve("state/improvement-consent.json")))
        assertTrue(Files.isRegularFile(target.resolve("state/improvement-consent.pending.json")))
        assertTrue(Files.isRegularFile(target.resolve("state/plugin/global/models.json")))
        // Regenerable or transient — never inherited.
        assertFalse(Files.exists(target.resolve("data/skills")))
        assertFalse(Files.exists(target.resolve("data/log")))
        assertFalse(Files.exists(target.resolve("config/node_modules")))
        assertFalse(Files.exists(target.resolve("state/locks")))
        assertFalse(Files.exists(target.resolve(".inherit-staging")))
        // The source is only ever read.
        assertTrue(Files.isRegularFile(source.resolve("data/deveco-stable.db")))
        assertTrue(Files.isRegularFile(source.resolve("data/auth.json")))
    }

    @Test
    fun validationRejectsMissingSessionsAndLeavesTargetUntouched() {
        populate(sessions = 3)

        val failed = try {
            copier(expectSessions = 5).run()
            false
        } catch (e: InheritanceCopier.CopyFailedException) {
            assertEquals(InheritanceCopier.CopyFailedException.Phase.VALIDATE, e.phase)
            true
        }
        assertTrue(failed)
        assertFalse(Files.exists(target.resolve("data")))
        assertFalse(Files.exists(target.resolve("config")))
        assertFalse(Files.exists(target.resolve(".inherit-staging")))
    }

    @Test
    fun plainSourceDbTrioLeavesNoPlainNamesBehind() {
        // Old-name trio in, stable trio out: deveco.db/-wal/-shm must never
        // appear in the target. The CLI's <db>.key credential key file rides
        // along with the same rename.
        populate(dbName = "deveco.db", sessions = 3)
        write("data/deveco.db-wal", "wal")
        write("data/deveco.db-shm", "shm")
        write("data/deveco.db.key", "key")

        copier(dbName = "deveco.db").run()

        assertTrue(Files.isRegularFile(target.resolve("data/deveco-stable.db")))
        assertTrue(Files.isRegularFile(target.resolve("data/deveco-stable.db-wal")))
        assertTrue(Files.isRegularFile(target.resolve("data/deveco-stable.db-shm")))
        assertTrue(Files.isRegularFile(target.resolve("data/deveco-stable.db.key")))
        assertFalse(Files.exists(target.resolve("data/deveco.db")))
        assertFalse(Files.exists(target.resolve("data/deveco.db-wal")))
        assertFalse(Files.exists(target.resolve("data/deveco.db-shm")))
        assertFalse(Files.exists(target.resolve("data/deveco.db.key")))
    }

    @Test
    fun loginOnlyCopiesAuthConfigAndStateButNoSessions() {
        populate()

        copier(dbName = null, loginOnly = true).run()

        // Credential stores ride along: the login-only fallback exists to
        // keep the user signed in (loadAccessTokenFromDisk reads auth.json).
        assertTrue(Files.isRegularFile(target.resolve("data/auth.json")))
        assertTrue(Files.isRegularFile(target.resolve("data/mcp-auth.json")))
        // Session data and session-adjacent state never land.
        assertFalse(Files.exists(target.resolve("data/deveco-stable.db")))
        assertFalse(Files.exists(target.resolve("data/plans")))
        assertFalse(Files.exists(target.resolve("data/trusted-paths.json")))
        assertTrue(Files.isRegularFile(target.resolve("config/token.enc")))
        assertTrue(Files.isRegularFile(target.resolve("config/deveco.jsonc")))
        assertTrue(Files.isRegularFile(target.resolve("state/kv.json")))
        assertTrue(Files.isRegularFile(target.resolve("state/improvement-consent.json")))
    }

    @Test
    fun copiedFilesKeepSourcePosixPermissions() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        populate()
        // Credential files are 0600 at the source; the copy must not widen
        // them to the umask default.
        Files.setPosixFilePermissions(
            source.resolve("data/auth.json"),
            PosixFilePermissions.fromString("rw-------"),
        )

        copier().run()

        assertEquals(
            "rw-------",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(target.resolve("data/auth.json"))),
        )
    }

    @Test
    fun sidecarsLandBeforeTheMainDbSoMidTrioFailureSelfHeals() {
        populate()
        write("data/deveco-stable.db-wal", "wal")
        write("data/deveco-stable.db-shm", "shm")
        write("data/deveco-stable.db.key", "key")
        // Occupy the main DB's destination: the move fails right after the
        // sidecars land, and the target must not yet carry a session-ful DB.
        val blocked = target.resolve("data/deveco-stable.db")
        Files.createDirectories(blocked)
        Files.write(blocked.resolve("occupied"), "x".toByteArray())

        val failed = try {
            copier().run()
            false
        } catch (e: InheritanceCopier.CopyFailedException) {
            assertEquals(InheritanceCopier.CopyFailedException.Phase.MOVE, e.phase)
            true
        }
        assertTrue(failed)
        assertTrue(Files.isRegularFile(target.resolve("data/deveco-stable.db-wal")))
        assertTrue(Files.isRegularFile(target.resolve("data/deveco-stable.db-shm")))
        // The credential key also lands before the main DB — a DB stranded
        // without its key would break every sealed credential row.
        assertTrue(Files.isRegularFile(target.resolve("data/deveco-stable.db.key")))
        // No session-carrying main DB: the next launch re-runs and self-heals.
        assertFalse(SessionDataProbe().hasSessions(target.resolve("data")))
    }

    @Test
    fun abortLeavesTargetUntouched() {
        populate()

        val failed = try {
            copier(abort = { true }).run()
            false
        } catch (e: InheritanceCopier.CopyFailedException) {
            assertEquals(InheritanceCopier.CopyFailedException.Phase.COPY, e.phase)
            true
        }
        assertTrue(failed)
        assertFalse(Files.exists(target.resolve("data")))
        assertFalse(Files.exists(target.resolve("config")))
        assertFalse(Files.exists(target.resolve("state")))
        assertFalse(Files.exists(target.resolve(".inherit-staging")))
    }

    @Test
    fun moveFailureSurfacesAsMovePhase() {
        populate()
        // An occupied destination for an early plan entry makes the move fail
        // with the target partially populated — that must surface as
        // Phase.MOVE (uncertain target), never as a retry-safe failure.
        val blocked = target.resolve("config/deveco.jsonc")
        Files.createDirectories(blocked)
        Files.write(blocked.resolve("occupied"), "x".toByteArray())

        val failed = try {
            copier().run()
            false
        } catch (e: InheritanceCopier.CopyFailedException) {
            assertEquals(InheritanceCopier.CopyFailedException.Phase.MOVE, e.phase)
            true
        }
        assertTrue(failed)
        // Config entries move before data: the DB trio never landed, so the
        // next launch re-runs inheritance and self-heals.
        assertFalse(Files.exists(target.resolve("data")))
        assertFalse(Files.exists(target.resolve("state")))
        assertFalse(Files.exists(target.resolve(".inherit-staging")))
    }
}
