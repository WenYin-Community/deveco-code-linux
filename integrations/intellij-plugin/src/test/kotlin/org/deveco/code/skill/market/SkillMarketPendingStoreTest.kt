package org.deveco.code.skill.market

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Unit tests for [SkillMarketPendingStore]: the cache directory is the single
 * source of pending truth (commit/list/remove, verify, sweep, roots, throttle).
 */
class SkillMarketPendingStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var cache: Path
    private lateinit var skillsRoot: Path

    @Before
    fun setUp() {
        cache = tmp.newFolder("cache").toPath()
        skillsRoot = tmp.newFolder("skills").toPath()
        SkillMarketPendingStore.cacheRootForTest = cache
    }

    @After
    fun tearDown() {
        SkillMarketPendingStore.cacheRootForTest = null
    }

    private fun meta(
        enName: String = "my-skill",
        version: String = "2.0.0",
        sha256: String = sha(zipBytes(enName)),
        root: Path = skillsRoot,
    ) = PendingMeta(enName, version, sha256, zipBytes(enName).size.toLong(), root.toString(), "2026-12-21T00:00:00+08:00")

    private fun zipBytes(enName: String): ByteArray = "zip-of-$enName".toByteArray()

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun commit(m: PendingMeta) {
        Files.write(SkillMarketPendingStore.downloadSlot(m.enName), zipBytes(m.enName))
        SkillMarketPendingStore.commit(m.enName, m)
    }

    // ---- commit / list / readMeta / remove ----

    @Test
    fun `commit lands the zip and sidecar and list returns it`() {
        val m = meta()
        commit(m)
        val listed = SkillMarketPendingStore.list()
        assertEquals(1, listed.size)
        assertEquals(m, listed[0])
        assertEquals(m, SkillMarketPendingStore.readMeta("my-skill"))
        assertTrue(Files.isRegularFile(SkillMarketPendingStore.zipPath("my-skill")))
    }

    @Test
    fun `a new commit for the same skill replaces the old package`() {
        commit(meta(version = "2.0.0"))
        commit(meta(version = "3.0.0"))
        val listed = SkillMarketPendingStore.list()
        assertEquals(1, listed.size)
        assertEquals("3.0.0", listed[0].version)
    }

    @Test
    fun `remove deletes zip sidecar and tmp leftovers`() {
        commit(meta())
        SkillMarketPendingStore.remove("my-skill")
        assertTrue(SkillMarketPendingStore.list().isEmpty())
        assertNull(SkillMarketPendingStore.readMeta("my-skill"))
        assertFalse(Files.exists(SkillMarketPendingStore.zipPath("my-skill")))
    }

    @Test
    fun `removeStrict succeeds silently for a normal package`() {
        commit(meta())
        SkillMarketPendingStore.removeStrict("my-skill")
        assertTrue(SkillMarketPendingStore.list().isEmpty())
        assertFalse(Files.exists(SkillMarketPendingStore.zipPath("my-skill")))
    }

    @Test
    fun `removeStrict throws when a file cannot be deleted`() {
        // The sidecar path made into a NON-EMPTY DIRECTORY: deleteIfExists fails
        // on both Windows and Linux — a portable stand-in for a locked file.
        commit(meta())
        val sidecar = cache.resolve("my-skill.json")
        Files.deleteIfExists(sidecar)
        val blocker = Files.createDirectory(sidecar)
        Files.writeString(blocker.resolve("child"), "keeps the directory non-empty")
        try {
            SkillMarketPendingStore.removeStrict("my-skill")
            fail("removeStrict should have thrown")
        } catch (e: java.io.IOException) {
            assertTrue("message should name the failing file", e.message!!.contains("my-skill.json"))
        }
        // The strict delete is best-effort across the four files before throwing.
        assertFalse(Files.exists(SkillMarketPendingStore.zipPath("my-skill")))
    }

    // ---- verify ----

    @Test
    fun `verify accepts an intact package and rejects a tampered one`() {
        val good = meta()
        commit(good)
        assertTrue(SkillMarketPendingStore.verify(good))
        Files.write(SkillMarketPendingStore.zipPath("my-skill"), "tampered".toByteArray())
        assertFalse(SkillMarketPendingStore.verify(good))
    }

    @Test
    fun `verify fails when the zip is missing`() {
        assertFalse(SkillMarketPendingStore.verify(meta()))
    }

    // ---- sweep ----

    @Test
    fun `sweep removes tmp files and half-committed pairs`() {
        Files.write(cache.resolve("my-skill.zip.tmp"), "partial".toByteArray())
        Files.write(cache.resolve("my-skill.json.tmp"), "{}".toByteArray())
        // zip without meta (crash between the two renames of a commit)
        Files.write(SkillMarketPendingStore.zipPath("orphan"), "zip".toByteArray())
        // meta without zip (externally removed package)
        Files.write(
            cache.resolve("ghost.json"),
            """{"enName":"ghost","version":"1","sha256":"aa","size":1,"skillsRoot":"x","downloadedAt":"t"}""".toByteArray(),
        )
        // a healthy entry stays
        commit(meta())

        SkillMarketPendingStore.sweep(emptyList())

        assertFalse(Files.exists(cache.resolve("my-skill.zip.tmp")))
        assertFalse(Files.exists(cache.resolve("my-skill.json.tmp")))
        assertFalse(Files.exists(SkillMarketPendingStore.zipPath("orphan")))
        assertFalse(Files.exists(cache.resolve("ghost.json")))
        assertEquals(1, SkillMarketPendingStore.list().size)
    }

    @Test
    fun `sweep drops a swap backup when the target exists and rolls it back when missing`() {
        val target = Files.createDirectories(skillsRoot.resolve("kept"))
        Files.writeString(target.resolve("SKILL.md"), "current")
        val backupOfKept = Files.createDirectories(skillsRoot.resolve(".kept.update-abc-123"))
        Files.writeString(backupOfKept.resolve("SKILL.md"), "backup")

        val backupOfGone = Files.createDirectories(skillsRoot.resolve(".gone.update-abc-123"))
        Files.writeString(backupOfGone.resolve("SKILL.md"), "resurrect me")

        SkillMarketPendingStore.sweep(listOf(skillsRoot))

        assertFalse(Files.exists(backupOfKept))
        assertTrue(Files.exists(skillsRoot.resolve("kept").resolve("SKILL.md")))
        // target was missing: the backup IS the skill's only copy — roll it back.
        assertTrue(Files.exists(skillsRoot.resolve("gone").resolve("SKILL.md")))
    }

    @Test
    fun `sweep deletes legacy dot-rollback keepsakes from the skills root`() {
        // Old layout: `.{name}.rollback` under skills/ was backend-discoverable AS the skill.
        val legacy = Files.createDirectories(skillsRoot.resolve(".my-skill.rollback"))
        Files.writeString(legacy.resolve("SKILL.md"), "previous version")
        SkillMarketPendingStore.sweep(listOf(skillsRoot))
        assertFalse(Files.exists(legacy))
    }

    @Test
    fun `removeRollback deletes the cache-side rollback keepsake`() {
        val rollback = Files.createDirectories(SkillMarketPendingStore.rollbackDir("my-skill"))
        Files.writeString(rollback.resolve("SKILL.md"), "previous version")
        SkillMarketPendingStore.removeRollback("my-skill")
        assertFalse(Files.exists(rollback))
    }

    @Test
    fun `sweep deletes orphan keepsakes and keeps live ones`() {
        val alive = Files.createDirectories(SkillMarketPendingStore.rollbackDir("alive"))
        Files.writeString(alive.resolve("SKILL.md"), "still installed")
        val orphan = Files.createDirectories(SkillMarketPendingStore.rollbackDir("gone"))
        Files.writeString(orphan.resolve("SKILL.md"), "uninstalled via CLI")

        SkillMarketPendingStore.sweep(emptyList(), isSkillAlive = { it == "alive" })

        assertTrue(Files.isDirectory(alive))
        assertFalse(Files.exists(orphan))
    }

    @Test
    fun `sweep skips the swap backup of a skill with an in-flight op`() {
        val backup = Files.createDirectories(skillsRoot.resolve(".busy.update-abc"))
        SkillMarketPendingStore.sweep(listOf(skillsRoot), isBusy = { it == "busy" })
        assertTrue(Files.exists(backup))
    }

    @Test
    fun `sweep drops an interrupted import staging without restoring it`() {
        // Crash mid-copy of a first install: an incomplete copy must NOT be rolled back.
        val staging = Files.createDirectories(skillsRoot.resolve(".fresh.import-abc-123"))
        Files.writeString(staging.resolve("SKILL.md"), "half-written")

        SkillMarketPendingStore.sweep(listOf(skillsRoot))

        assertFalse(Files.exists(staging))
        assertFalse(Files.exists(skillsRoot.resolve("fresh")))
    }

    @Test
    fun `sweep drops an import staging superseded by a later successful install`() {
        // The user re-ran the import after the crash: the live target is the
        // real install, the old staging is pure garbage.
        val target = Files.createDirectories(skillsRoot.resolve("fresh"))
        Files.writeString(target.resolve("SKILL.md"), "installed")
        val staging = Files.createDirectories(skillsRoot.resolve(".fresh.import-abc-123"))
        Files.writeString(staging.resolve("SKILL.md"), "half-written")

        SkillMarketPendingStore.sweep(listOf(skillsRoot))

        assertFalse(Files.exists(staging))
        assertTrue(Files.exists(target.resolve("SKILL.md")))
    }

    @Test
    fun `sweep skips the import staging of a skill with an in-flight op`() {
        val staging = Files.createDirectories(skillsRoot.resolve(".busy.import-abc"))
        SkillMarketPendingStore.sweep(listOf(skillsRoot), isBusy = { it == "busy" })
        assertTrue(Files.exists(staging))
    }

    // ---- roots / throttle / snapshot ----

    @Test
    fun `rememberRoot and knownRoots roundtrip and include pending metas roots`() {
        commit(meta())
        val otherRoot = tmp.newFolder("other-skills").toPath()
        SkillMarketPendingStore.rememberRoot(otherRoot)
        val roots = SkillMarketPendingStore.knownRoots().map { it.toString() }
        assertEquals(setOf(skillsRoot.toString(), otherRoot.toString()), roots.toSet())
    }

    @Test
    fun `dropStaleRooted removes pendings recorded against a moved root`() {
        commit(meta(root = skillsRoot))
        val liveRoot = tmp.newFolder("moved-skills").toPath()
        SkillMarketPendingStore.dropStaleRooted(liveRoot)
        assertTrue(SkillMarketPendingStore.list().isEmpty())
        // A pending recorded against the live root survives.
        commit(meta(enName = "fresh", root = liveRoot))
        SkillMarketPendingStore.dropStaleRooted(liveRoot)
        assertEquals(1, SkillMarketPendingStore.list().size)
    }

    @Test
    fun `throttle blocks re-checks inside the interval and allows them after`() {
        val now = 1_000_000L
        SkillMarketPendingStore.markChecked(now)
        assertFalse(SkillMarketPendingStore.shouldCheck(nowMillis = now + 1))
        assertTrue(
            SkillMarketPendingStore.shouldCheck(
                nowMillis = now + SkillMarketConfig.CHECK_THROTTLE_MS,
                throttleMs = SkillMarketConfig.CHECK_THROTTLE_MS,
            ),
        )
    }

    @Test
    fun `builtin snapshot roundtrips`() {
        assertTrue(SkillMarketPendingStore.builtinSnapshot().isEmpty())
        SkillMarketPendingStore.saveBuiltinSnapshot(setOf("deveco-cli", "harness"))
        assertEquals(setOf("deveco-cli", "harness"), SkillMarketPendingStore.builtinSnapshot())
    }
}
