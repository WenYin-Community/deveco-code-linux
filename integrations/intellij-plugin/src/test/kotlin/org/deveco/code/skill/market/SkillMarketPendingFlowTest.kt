package org.deveco.code.skill.market

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pending consumption flow (SkillMarketManager.installPending — the shared
 * checkpoint): guards reject and DELETE, ≠ semantics, superseded-pending
 * timestamps, corrupt drops, happy path.
 */
class SkillMarketPendingFlowTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var cache: Path
    private lateinit var skillsRoot: Path

    @Before
    fun setUp() {
        cache = tmp.newFolder("cache").toPath()
        skillsRoot = tmp.newFolder("skills").toPath()
        SkillMarketPendingStore.cacheRootForTest = cache
        SkillMarketManager.stateServiceForTest = SkillMarketStateService()
    }

    @After
    fun tearDown() {
        SkillMarketPendingStore.cacheRootForTest = null
        SkillMarketManager.stateServiceForTest = null
    }

    private fun skillZip(enName: String, body: String): Path {
        val zip = tmp.newFolder("zips").toPath().resolve("$enName-${System.nanoTime()}.zip")
        ZipOutputStream(Files.newOutputStream(zip)).use { out ->
            out.putNextEntry(ZipEntry("SKILL.md"))
            out.write("---\nname: $enName\ndescription: \"market skill\"\n---\n\n$body\n".toByteArray())
            out.closeEntry()
        }
        return zip
    }

    private fun sha(file: Path): String = MessageDigest.getInstance("SHA-256").let { digest ->
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun installOld(enName: String, version: String) {
        val dir = Files.createDirectories(skillsRoot.resolve(enName))
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: $enName\ndescription: \"old\"\n---\n\nold body\n")
        SkillMarketManager.stateServiceForTest!!.record(enName, version, "old-sha")
    }

    private fun pendingOf(
        enName: String,
        version: String,
        sha: String? = null,
        // "Just downloaded": strictly after any record this test wrote moments earlier,
        // which is the normal update channel's temporal order.
        downloadedAt: String = OffsetDateTime.now().plusSeconds(1).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
    ): PendingMeta {
        val zip = skillZip(enName, "new body $version")
        Files.copy(zip, SkillMarketPendingStore.downloadSlot(enName), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val m = PendingMeta(
            enName = enName,
            version = version,
            sha256 = sha ?: sha(zip),
            size = Files.size(zip),
            skillsRoot = skillsRoot.toAbsolutePath().normalize().toString(),
            downloadedAt = downloadedAt,
        )
        SkillMarketPendingStore.commit(enName, m)
        return m
    }

    private fun resultOf(result: SkillOpResult): Pair<SkillOpError, String> = when (result) {
        is SkillOpResult.Failure -> result.kind to result.message
        is SkillOpResult.Success -> throw IllegalStateException("expected a failure, got $result")
    }

    // ---- guards: rejected and the package is deleted ----

    @Test
    fun `guard 1 - an uninstalled skill is not resurrected`() {
        val m = pendingOf("gone", "2.0.0")
        // No registry record at all (uninstalled after download).
        val (kind, _) = resultOf(SkillMarketManager.installPending(null, m))
        assertEquals(SkillOpError.SKIPPED, kind)
        assertTrue(SkillMarketPendingStore.list().isEmpty())
    }

    @Test
    fun `guard 2 - a manually deleted directory is not resurrected`() {
        installOld("wiped", "1.0.0")
        Files.deleteIfExists(skillsRoot.resolve("wiped").resolve("SKILL.md"))
        Files.deleteIfExists(skillsRoot.resolve("wiped"))
        val m = pendingOf("wiped", "2.0.0")
        val (kind, _) = resultOf(SkillMarketManager.installPending(null, m))
        assertEquals(SkillOpError.SKIPPED, kind)
        assertTrue(SkillMarketPendingStore.list().isEmpty())
    }

    @Test
    fun `guard 3 - an equal version is a no-op skip (crash after install, before clearing pending)`() {
        installOld("settled", "2.0.0")
        val m = pendingOf("settled", "2.0.0")
        val (kind, _) = resultOf(SkillMarketManager.installPending(null, m))
        assertEquals(SkillOpError.SKIPPED, kind)
        assertTrue(SkillMarketPendingStore.list().isEmpty())
    }

    @Test
    fun `guard 3 - a LOWER package version still installs (server rollback propagates)`() {
        // Record at 3.0.0, package at 2.0.0 — the market rolled latest back to
        // 2.0.0 and the auto chain downloaded it: the apply must follow.
        installOld("rolled-back", "3.0.0")
        val m = pendingOf("rolled-back", "2.0.0")
        val result = SkillMarketManager.installPending(null, m)
        assertTrue("expected success, got $result", result is SkillOpResult.Success)
        assertEquals("2.0.0", SkillMarketManager.stateServiceForTest!!.recordOf("rolled-back")!!.version)
    }

    @Test
    fun `guard 3b - a pending downloaded before the install is skipped (crash window after a manual update)`() {
        // A manual update installed 3.0.0 but crashed (or failed cleanup) before
        // removing the 2.0.0 package: applying it now would roll the skill back.
        installOld("leftover", "3.0.0")
        val m = pendingOf("leftover", "2.0.0", downloadedAt = "2000-01-01T00:00:00+08:00")
        val (kind, _) = resultOf(SkillMarketManager.installPending(null, m))
        assertEquals(SkillOpError.SKIPPED, kind)
        // The record keeps the newer version and the stale package is deleted.
        assertEquals("3.0.0", SkillMarketManager.stateServiceForTest!!.recordOf("leftover")!!.version)
        assertTrue(SkillMarketPendingStore.list().isEmpty())
    }

    @Test
    fun `guard 4 - the offline builtin snapshot rejects the install`() {
        installOld("now-builtin", "1.0.0")
        SkillMarketPendingStore.saveBuiltinSnapshot(setOf("now-builtin"))
        val m = pendingOf("now-builtin", "2.0.0")
        val (kind, _) = resultOf(SkillMarketManager.installPending(null, m))
        assertEquals(SkillOpError.SKIPPED, kind)
        assertTrue(SkillMarketPendingStore.list().isEmpty())
    }

    @Test
    fun `a corrupt package fails verification and is deleted`() {
        installOld("corrupt", "1.0.0")
        val m = pendingOf("corrupt", "2.0.0", sha = "0000000000000000000000000000000000000000000000000000000000000000")
        val (kind, _) = resultOf(SkillMarketManager.installPending(null, m))
        assertEquals(SkillOpError.VERIFY_FAILED, kind)
        assertTrue(SkillMarketPendingStore.list().isEmpty())
    }

    // ---- the happy path ----

    @Test
    fun `pre-spawn apply installs from the cached package, records, deletes and rotates rollback`() {
        installOld("my-skill", "1.0.0")
        val m = pendingOf("my-skill", "2.0.0")

        val result = SkillMarketManager.installPending(null, m)

        assertTrue("expected success, got $result", result is SkillOpResult.Success)
        val record = SkillMarketManager.stateServiceForTest!!.recordOf("my-skill")!!
        assertEquals("2.0.0", record.version)
        // The package is consumed.
        assertTrue(SkillMarketPendingStore.list().isEmpty())
        assertFalse(Files.exists(SkillMarketPendingStore.zipPath("my-skill")))
        // The new version is on disk.
        assertTrue(Files.readString(skillsRoot.resolve("my-skill").resolve("SKILL.md")).contains("new body 2.0.0"))
        // The previous version was rotated into the rollback keepsake — which
        // must live under the CACHE, not the skills root (backend discovery).
        val rollback = SkillMarketPendingStore.rollbackDir("my-skill")
        assertTrue(Files.isDirectory(rollback))
        assertTrue(Files.readString(rollback.resolve("SKILL.md")).contains("old body"))
        assertTrue(!Files.exists(skillsRoot.resolve(".my-skill.rollback")))
    }

    @Test
    fun `an in-flight op is rejected with IN_PROGRESS and the package is kept`() {
        installOld("locked", "1.0.0")
        val m = pendingOf("locked", "2.0.0")
        SkillMarketManager.tryBeginOp("locked")
        try {
            val (kind, _) = resultOf(SkillMarketManager.installPending(null, m))
            assertEquals(SkillOpError.IN_PROGRESS, kind)
            // The package survives — the op holder is still running.
            assertEquals(1, SkillMarketPendingStore.list().size)
        } finally {
            SkillMarketManager.endOp("locked")
        }
    }

    // ---- the manual cached-package preference (link A meets link B) ----

    @Test
    fun `installPending uses the cached zip without re-downloading`() {
        installOld("cached", "1.0.0")
        val m = pendingOf("cached", "2.0.0")
        // The cached zip is byte-identical to what a download would produce —
        // consumption is local only (zero network by construction here).
        val result = SkillMarketManager.installPending(null, m)
        assertTrue(result is SkillOpResult.Success)
        assertEquals("2.0.0", SkillMarketManager.stateServiceForTest!!.recordOf("cached")!!.version)
    }
}
