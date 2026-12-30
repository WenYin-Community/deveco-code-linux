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
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pre-spawn apply (SkillMarketStartupApply): the sweep settles crash leftovers
 * once per process — a reconnect must not re-sweep — and a valid pending lands
 * before the backend reads the skills directory.
 */
class SkillMarketStartupApplyTest {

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
        SkillMarketStartupApply.resetForTest()
        // The IDE-derived root must agree with the pendings' root unless the
        // test specifically stages a root migration.
        SkillMarketStartupApply.ideSkillsRootForTest = skillsRoot
    }

    @After
    fun tearDown() {
        SkillMarketPendingStore.cacheRootForTest = null
        SkillMarketManager.stateServiceForTest = null
        SkillMarketStartupApply.ideSkillsRootForTest = null
        SkillMarketStartupApply.resetForTest()
    }

    @Test
    fun `sweep runs once per process - a reconnect never re-sweeps`() {
        val orphan = cache.resolve("orphan.tmp")
        Files.writeString(orphan, "stale")

        // First connect of the process: the sweep settles crash leftovers.
        SkillMarketStartupApply.applyPendingBeforeSpawn()
        assertFalse(Files.exists(orphan))

        // A reconnect in the SAME process must not sweep again: a fresh tmp
        // file — e.g. an in-flight background download's .zip.tmp — survives.
        val inFlight = cache.resolve("in-flight.zip.tmp")
        Files.writeString(inFlight, "downloading")
        SkillMarketStartupApply.applyPendingBeforeSpawn()
        assertTrue(Files.exists(inFlight))
    }

    @Test
    fun `a valid pending survives the sweep and is applied before the backend spawns`() {
        val dir = Files.createDirectories(skillsRoot.resolve("my-skill"))
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: my-skill\ndescription: \"old\"\n---\n\nold body\n")
        SkillMarketManager.stateServiceForTest!!.record("my-skill", "1.0.0", "old-sha")

        val zip = tmp.newFolder("zips").toPath().resolve("my-skill.zip")
        ZipOutputStream(Files.newOutputStream(zip)).use { out ->
            out.putNextEntry(ZipEntry("SKILL.md"))
            out.write("---\nname: my-skill\ndescription: \"market skill\"\n---\n\nnew body 2.0.0\n".toByteArray())
            out.closeEntry()
        }
        val sha = MessageDigest.getInstance("SHA-256").let { digest ->
            Files.newInputStream(zip).use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        Files.copy(zip, SkillMarketPendingStore.downloadSlot("my-skill"), StandardCopyOption.REPLACE_EXISTING)
        SkillMarketPendingStore.commit(
            "my-skill",
            PendingMeta(
                enName = "my-skill",
                version = "2.0.0",
                sha256 = sha,
                size = Files.size(zip),
                skillsRoot = skillsRoot.toAbsolutePath().normalize().toString(),
                downloadedAt = OffsetDateTime.now().plusSeconds(1).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            ),
        )

        val applied = SkillMarketStartupApply.applyPendingBeforeSpawn()

        assertEquals(1, applied)
        assertEquals("2.0.0", SkillMarketManager.stateServiceForTest!!.recordOf("my-skill")!!.version)
        assertTrue(Files.readString(skillsRoot.resolve("my-skill").resolve("SKILL.md")).contains("new body 2.0.0"))
        assertTrue(SkillMarketPendingStore.list().isEmpty())
    }

    /** Writes roots.json so [SkillMarketPendingStore.rememberedRoot] returns [root]. */
    private fun rememberRoot(root: Path) {
        Files.writeString(
            cache.resolve("roots.json"),
            "{\"skillsRoot\":\"${root.toAbsolutePath().normalize().toString().replace("\\", "\\\\")}\"}",
        )
    }

    @Test
    fun `a pending recorded against a stale root is dropped before applying`() {
        // The root migrated to another directory after the download: the pending
        // still names the dead root and would install into it. roots.json knows
        // the last live root — the pre-spawn reconcile must drop the package.
        val dir = Files.createDirectories(skillsRoot.resolve("my-skill"))
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: my-skill\ndescription: \"old\"\n---\n\nold body\n")
        SkillMarketManager.stateServiceForTest!!.record("my-skill", "1.0.0", "old-sha")
        rememberRoot(skillsRoot.resolve("migrated-elsewhere"))

        val zip = tmp.newFolder("zips2").toPath().resolve("my-skill.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(zip)).use { out ->
            out.putNextEntry(java.util.zip.ZipEntry("SKILL.md"))
            out.write("---\nname: my-skill\ndescription: \"new\"\n---\n\nnew body\n".toByteArray())
            out.closeEntry()
        }
        Files.copy(zip, SkillMarketPendingStore.downloadSlot("my-skill"), StandardCopyOption.REPLACE_EXISTING)
        SkillMarketPendingStore.commit(
            "my-skill",
            PendingMeta(
                enName = "my-skill",
                version = "2.0.0",
                sha256 = "irrelevant-for-the-root-drop",
                size = Files.size(zip),
                skillsRoot = skillsRoot.toAbsolutePath().normalize().toString(),
                downloadedAt = OffsetDateTime.now().plusSeconds(1).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            ),
        )

        val applied = SkillMarketStartupApply.applyPendingBeforeSpawn()

        assertEquals(0, applied)
        // The stale package is gone and the disk keeps the pre-migration content.
        assertTrue(SkillMarketPendingStore.list().isEmpty())
        assertTrue(Files.readString(skillsRoot.resolve("my-skill").resolve("SKILL.md")).contains("old body"))
    }

    @Test
    fun `a pending matching the remembered root is kept and applied`() {
        // False-drop guard: the pending was downloaded against the CURRENT root
        // and roots.json agrees — the reconcile must not touch it.
        rememberRoot(skillsRoot)

        val dir = Files.createDirectories(skillsRoot.resolve("kept-skill"))
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: kept-skill\ndescription: \"old\"\n---\n\nold body\n")
        SkillMarketManager.stateServiceForTest!!.record("kept-skill", "1.0.0", "old-sha")

        val zip = tmp.newFolder("zips3").toPath().resolve("kept-skill.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(zip)).use { out ->
            out.putNextEntry(java.util.zip.ZipEntry("SKILL.md"))
            out.write("---\nname: kept-skill\ndescription: \"new\"\n---\n\nnew body 2.0.0\n".toByteArray())
            out.closeEntry()
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        Files.newInputStream(zip).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        Files.copy(zip, SkillMarketPendingStore.downloadSlot("kept-skill"), StandardCopyOption.REPLACE_EXISTING)
        SkillMarketPendingStore.commit(
            "kept-skill",
            PendingMeta(
                enName = "kept-skill",
                version = "2.0.0",
                sha256 = sha,
                size = Files.size(zip),
                skillsRoot = skillsRoot.toAbsolutePath().normalize().toString(),
                downloadedAt = OffsetDateTime.now().plusSeconds(1).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            ),
        )

        val applied = SkillMarketStartupApply.applyPendingBeforeSpawn()

        assertEquals(1, applied)
        assertTrue(Files.readString(skillsRoot.resolve("kept-skill").resolve("SKILL.md")).contains("new body 2.0.0"))
    }

    @Test
    fun `a pending older than an IDE upgrade is dropped via the IDE-derived root`() {
        // IDE upgrade renamed the system directory: BOTH the pending and
        // roots.json still name the OLD root (rememberedRoot cannot see this),
        // while the IDE derives the NEW root from its own system path.
        val oldRoot = tmp.newFolder("old-system").toPath()
        val dir = Files.createDirectories(oldRoot.resolve("my-skill"))
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: my-skill\ndescription: \"old\"\n---\n\nold body\n")
        SkillMarketManager.stateServiceForTest!!.record("my-skill", "1.0.0", "old-sha")
        rememberRoot(oldRoot)

        val zip = tmp.newFolder("zips4").toPath().resolve("my-skill.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(zip)).use { out ->
            out.putNextEntry(java.util.zip.ZipEntry("SKILL.md"))
            out.write("---\nname: my-skill\ndescription: \"new\"\n---\n\nnew body\n".toByteArray())
            out.closeEntry()
        }
        Files.copy(zip, SkillMarketPendingStore.downloadSlot("my-skill"), StandardCopyOption.REPLACE_EXISTING)
        SkillMarketPendingStore.commit(
            "my-skill",
            PendingMeta(
                enName = "my-skill",
                version = "2.0.0",
                sha256 = "irrelevant-for-the-root-drop",
                size = Files.size(zip),
                skillsRoot = oldRoot.toAbsolutePath().normalize().toString(),
                downloadedAt = OffsetDateTime.now().plusSeconds(1).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            ),
        )

        val applied = SkillMarketStartupApply.applyPendingBeforeSpawn()

        // The stale package is dropped — never installed into the dead old root.
        assertEquals(0, applied)
        assertTrue(SkillMarketPendingStore.list().isEmpty())
        assertTrue(Files.readString(oldRoot.resolve("my-skill").resolve("SKILL.md")).contains("old body"))
    }
}
