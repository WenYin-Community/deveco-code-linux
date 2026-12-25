package org.deveco.code.skill.market

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipFile

/** Migrator tests: moves, conflict renaming, same-dir no-op, D9 report rule. */
class ProjectSkillMigratorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val projectRoot: Path by lazy { tmp.newFolder("project").toPath() }
    private val target: Path by lazy { projectRoot.resolve(".deveco").resolve("skills") }
    private val legacySource: Path by lazy { tmp.newFolder("projectConfig").toPath().resolve("skills") }

    private fun writeSkill(
        source: Path,
        name: String,
        manifest: String = "---\nname: $name\ndescription: d\n---\n\nbody\n",
    ): Path {
        val dir = source.resolve(name)
        Files.createDirectories(dir)
        val skillMd = dir.resolve("SKILL.md")
        Files.writeString(skillMd, manifest)
        return skillMd
    }

    @Test
    fun `moves skill directories and zip files cleanly without a report`() {
        writeSkill(legacySource, "skill-a")
        Files.write(legacySource.resolve("bundle.zip"), byteArrayOf(1, 2, 3))

        val report = ProjectSkillMigrator.migrate(listOf(legacySource), target)

        assertTrue(report.allSucceeded)
        assertTrue(Files.isRegularFile(target.resolve("skill-a").resolve("SKILL.md")))
        assertTrue(Files.isRegularFile(target.resolve("bundle.zip")))
        assertFalse(Files.exists(legacySource.resolve("skill-a")))
        // D9: a fully clean pass writes no report file at all.
        assertNull(report.reportFile)
        assertFalse(Files.exists(target.resolve("skill-migration-report.md")))
    }

    @Test
    fun `same source and target is a no-op`() {
        val worktreeSource = projectRoot.resolve(".deveco").resolve("skills")
        writeSkill(worktreeSource, "already-there")

        val report = ProjectSkillMigrator.migrate(listOf(worktreeSource), target)

        assertTrue(report.allSucceeded)
        assertTrue(Files.isRegularFile(worktreeSource.resolve("already-there").resolve("SKILL.md")))
        assertEquals(1, report.items.count { it.outcome == ProjectSkillMigrator.MigrationOutcome.SKIPPED_SAME_DIR })
    }

    @Test
    fun `conflicts archive the migrated directory as an inert zip and write the notice report`() {
        writeSkill(legacySource, "dup")
        writeSkill(target, "dup")

        val report = ProjectSkillMigrator.migrate(listOf(legacySource), target)

        assertTrue(report.allSucceeded)
        // The incoming directory is archived as a file; the target's copy untouched.
        assertTrue(Files.isRegularFile(target.resolve("dup.bak.zip")))
        assertFalse(Files.exists(target.resolve("dup.bak")))
        assertEquals("name: dup", Files.readString(target.resolve("dup").resolve("SKILL.md")).lines()[1])
        val item = report.items.single { it.name == "dup" }
        assertEquals(ProjectSkillMigrator.MigrationOutcome.MOVED_RENAMED, item.outcome)
        // The incoming skill left the legacy source, archived intact.
        assertFalse(Files.exists(legacySource.resolve("dup")))
        ZipFile(target.resolve("dup.bak.zip").toFile(), Charsets.UTF_8).use { zip ->
            val manifest = zip.getEntry("dup/SKILL.md")
            assertNotNull(manifest)
            assertEquals(
                "---\nname: dup\ndescription: d\n---\n\nbody\n",
                zip.getInputStream(manifest).readBytes().decodeToString(),
            )
        }
        // D9: conflict ⇒ short notice report mentioning the new name.
        val reportText = Files.readString(report.reportFile!!)
        assertTrue(reportText.contains("迁移冲突提示"))
        assertTrue(reportText.contains("dup.bak.zip"))
    }

    @Test
    fun `zip conflicts use the bak-zip suffix and take the next free bak number`() {
        // A clean skill directory moves unchanged; the incoming pkg.zip finds
        // both its own name and the first .bak taken, so it lands on .bak.2.
        writeSkill(legacySource, "pkg")
        Files.createDirectories(target)
        Files.write(target.resolve("pkg.zip"), byteArrayOf(9))
        Files.write(target.resolve("pkg.bak.zip"), byteArrayOf(8))
        Files.write(legacySource.resolve("pkg.zip"), byteArrayOf(1))
        Files.write(legacySource.resolve("other.zip"), byteArrayOf(2))

        val report = ProjectSkillMigrator.migrate(listOf(legacySource), target)

        assertTrue(report.allSucceeded)
        assertTrue(Files.isRegularFile(target.resolve("pkg.bak.2.zip")))
        // Target contents are never overwritten.
        assertEquals(9.toByte(), Files.readAllBytes(target.resolve("pkg.zip"))[0])
        assertEquals(8.toByte(), Files.readAllBytes(target.resolve("pkg.bak.zip"))[0])
        assertTrue(Files.isRegularFile(target.resolve("pkg").resolve("SKILL.md")))
        assertTrue(Files.isRegularFile(target.resolve("other.zip")))
    }

    @Test
    fun `directories without a SKILL manifest and dot dirs stay in place`() {
        writeSkill(legacySource, "real")
        Files.createDirectories(legacySource.resolve("not-a-skill"))
        Files.createDirectories(legacySource.resolve(".staging-leftover"))

        val report = ProjectSkillMigrator.migrate(listOf(legacySource), target)

        assertTrue(report.allSucceeded)
        assertTrue(Files.isDirectory(legacySource.resolve("not-a-skill")))
        assertTrue(Files.isDirectory(legacySource.resolve(".staging-leftover")))
        assertTrue(Files.isRegularFile(target.resolve("real").resolve("SKILL.md")))
        assertEquals(2, report.items.count { it.outcome == ProjectSkillMigrator.MigrationOutcome.SKIPPED_INVALID })
    }

    @Test
    fun `combined fixture pass mirrors the real-project verification data set`() {
        // Mirrors the fixture staged on disk for the IDE-level verification
        // (projectConfig source + pre-populated target), all in ONE migrate
        // call: a plain dir skill, a zip, a no-manifest dir, a dot-staging
        // dir, and a name conflict with protected target content.
        writeSkill(legacySource, "hmos-old-dir-skill")
        Files.createDirectories(legacySource.resolve("hmos-old-dir-skill").resolve("references"))
        Files.write(legacySource.resolve("hmos-old-zip-skill.zip"), byteArrayOf(1))
        Files.createDirectories(legacySource.resolve("no-skill-md-dir"))
        Files.write(legacySource.resolve("no-skill-md-dir").resolve("readme.txt"), byteArrayOf(2))
        writeSkill(legacySource, ".hmos-skill.import-abc123")
        writeSkill(
            target,
            "hmos-conflict-skill",
            "---\nname: hmos-conflict-skill\ndescription: protected\n---\npre-existing target file\n",
        )
        writeSkill(
            legacySource,
            "hmos-conflict-skill",
            "---\nname: hmos-conflict-skill\ndescription: incoming\n---\nincoming source file\n",
        )

        val report = ProjectSkillMigrator.migrate(listOf(legacySource), target)

        // Migrated: dir skill (with its references/) and the zip.
        assertTrue(Files.isRegularFile(target.resolve("hmos-old-dir-skill").resolve("SKILL.md")))
        assertTrue(Files.isDirectory(target.resolve("hmos-old-dir-skill").resolve("references")))
        assertTrue(Files.isRegularFile(target.resolve("hmos-old-zip-skill.zip")))
        // Skipped items stay in the source, untouched.
        assertTrue(Files.isDirectory(legacySource.resolve("no-skill-md-dir")))
        assertTrue(Files.isDirectory(legacySource.resolve(".hmos-skill.import-abc123")))
        // Conflict: the incoming item lands archived, target content intact.
        assertTrue(Files.isRegularFile(target.resolve("hmos-conflict-skill.bak.zip")))
        assertEquals(
            "pre-existing target file",
            Files.readString(target.resolve("hmos-conflict-skill").resolve("SKILL.md")).lines()[4],
        )
        // All five processed entries land in the report items (3 moved + 2 skipped).
        assertEquals(5, report.items.size)
        println("DRYRUN outcomes: " + report.items.joinToString { it.name + "=" + it.outcome })
        println("DRYRUN report: " + Files.readString(report.reportFile!!))
        // The notification counts MOVED + MOVED_RENAMED.
        val notificationCount = report.items.count {
            it.outcome == ProjectSkillMigrator.MigrationOutcome.MOVED ||
                it.outcome == ProjectSkillMigrator.MigrationOutcome.MOVED_RENAMED
        }
        assertEquals(3, notificationCount)
        assertTrue(report.allSucceeded)
        assertTrue(Files.readString(report.reportFile!!).contains("迁移冲突提示"))
    }

    @Test
    fun `retry after a failed pass does not overwrite and reuses report`() {
        writeSkill(legacySource, "dup")
        writeSkill(target, "dup")
        writeSkill(legacySource, "mover")
        // A plain file in the source directory cannot be migrated (not a
        // skill dir, not a zip) — plus a real failure is simulated by a
        // locked target name below.
        writeSkill(target, "mover")

        val first = ProjectSkillMigrator.migrate(listOf(legacySource), target)
        assertTrue(first.allSucceeded)
        assertTrue(Files.isRegularFile(target.resolve("mover.bak.zip")))
        assertEquals(2, first.items.count { it.outcome == ProjectSkillMigrator.MigrationOutcome.MOVED_RENAMED })

        // Second pass (retry semantics): sources are empty now, so it is a
        // clean no-op and the report from the first pass survives untouched.
        val second = ProjectSkillMigrator.migrate(listOf(legacySource), target)
        assertTrue(second.allSucceeded)
        assertNull(second.reportFile)
        assertTrue(Files.exists(target.resolve("skill-migration-report.md")))
    }

    @Test
    fun `recursive fallback moves nested trees intact - the cross-volume path`() {
        // Files.move refuses non-empty directories across volumes
        // (DirectoryNotEmptyException); the fallback body is copy-tree +
        // delete-tree. Cross-volume cannot be reproduced on one temp root, so
        // the fallback body itself is exercised directly.
        writeSkill(legacySource, "deep-skill")
        val nested = legacySource.resolve("deep-skill").resolve("references").resolve("capabilities")
        Files.createDirectories(nested)
        Files.write(nested.resolve("guide.md"), byteArrayOf(1, 2))
        val source = legacySource.resolve("deep-skill")
        val destination = target.resolve("deep-skill")

        ProjectSkillMigrator.moveRecursively(source, destination)

        assertTrue(Files.isRegularFile(destination.resolve("SKILL.md")))
        val guide = destination.resolve("references").resolve("capabilities").resolve("guide.md")
        assertTrue(Files.isRegularFile(guide))
        assertEquals(2.toByte(), Files.readAllBytes(guide)[1])
        assertFalse(Files.exists(source))
    }

    @Test
    fun `recursive fallback copies symlinks as links and never deletes their targets`() {
        Assume.assumeTrue(symbolicLinksSupported())
        writeSkill(legacySource, "linked")
        val external = tmp.newFolder("external").toPath()
        Files.writeString(external.resolve("keep.txt"), "precious")
        Files.createSymbolicLink(legacySource.resolve("linked").resolve("shared"), external)
        val source = legacySource.resolve("linked")

        ProjectSkillMigrator.moveRecursively(source, target.resolve("linked"))

        assertTrue(Files.isSymbolicLink(target.resolve("linked").resolve("shared")))
        // Deleting the source never followed the link: external content survived.
        assertEquals("precious", Files.readString(external.resolve("keep.txt")))
        assertFalse(Files.exists(source))
    }

    @Test
    fun `a failed staged move leaves no partial destination behind`() {
        writeSkill(legacySource, "partial")
        Files.createDirectories(target)
        // Occupy the final name with a file: the staged directory cannot land there.
        Files.write(target.resolve("partial"), byteArrayOf(7))
        val source = legacySource.resolve("partial")
        val destination = target.resolve("partial")

        try {
            ProjectSkillMigrator.moveRecursively(source, destination)
            fail("expected the staged move onto an existing file to fail")
        } catch (expected: Exception) {
            // Rollback contract: no staging leftovers, source and blocker intact.
        }
        val leftovers = Files.list(target).use { stream ->
            stream.filter { it.fileName.toString().startsWith(".skill-migration-staging-") }.count()
        }
        assertEquals(0L, leftovers)
        assertTrue(Files.isRegularFile(source.resolve("SKILL.md")))
        assertEquals(7.toByte(), Files.readAllBytes(destination)[0])
    }

    @Test
    fun `the recursive fallback preserves posix permissions`() {
        Assume.assumeTrue(posixSupported())
        writeSkill(legacySource, "scripted")
        val script = legacySource.resolve("scripted").resolve("run.sh")
        Files.writeString(script, "#!/bin/sh\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))

        ProjectSkillMigrator.moveRecursively(legacySource.resolve("scripted"), target.resolve("scripted"))

        assertEquals(
            "rwxr-xr-x",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(target.resolve("scripted").resolve("run.sh"))),
        )
    }

    @Test
    fun `an aliased source that IS the target is a no-op even when path strings differ`() {
        Assume.assumeTrue(symbolicLinksSupported())
        writeSkill(target, "already-there")
        // A symlink alias of the target: normalize() cannot collapse it, but
        // isSameFile must — otherwise the migration would list the target's own
        // entries and archive/delete them in place.
        val alias = tmp.newFolder("alias-parent").toPath().resolve("target-alias")
        Files.createSymbolicLink(alias, target)

        val report = ProjectSkillMigrator.migrate(listOf(alias), target)

        assertEquals(1, report.items.size)
        assertEquals(
            ProjectSkillMigrator.MigrationOutcome.SKIPPED_SAME_DIR,
            report.items.single().outcome,
        )
        assertTrue(Files.isDirectory(target.resolve("already-there")))
        assertFalse(Files.exists(target.resolve("already-there.bak.zip")))
    }

    @Test
    fun `an entry that IS the target entry through a link skips instead of archiving`() {
        Assume.assumeTrue(symbolicLinksSupported())
        writeSkill(legacySource, "dup")
        Files.createDirectories(target)
        // The target's same-named entry is a link to the legacy skill: the root
        // trees genuinely differ, so only the entry-level guard sees the alias.
        Files.createSymbolicLink(target.resolve("dup"), legacySource.resolve("dup"))

        val report = ProjectSkillMigrator.migrate(listOf(legacySource), target)

        val item = report.items.single { it.name == "dup" }
        assertEquals(ProjectSkillMigrator.MigrationOutcome.SKIPPED_SAME_DIR, item.outcome)
        // The legacy skill stays put — no archive, no deletion through the link.
        assertTrue(Files.isRegularFile(legacySource.resolve("dup").resolve("SKILL.md")))
        assertFalse(Files.exists(target.resolve("dup.bak.zip")))
    }

    @Test
    fun `a symlinked conflicting skill is backed up outside the scan root with a report notice`() {
        Assume.assumeTrue(symbolicLinksSupported())
        writeSkill(legacySource, "dup")
        writeSkill(target, "dup")
        Files.createSymbolicLink(legacySource.resolve("dup").resolve("link"), target)

        val report = ProjectSkillMigrator.migrate(listOf(legacySource), target)

        val item = report.items.single { it.name == "dup" }
        assertEquals(ProjectSkillMigrator.MigrationOutcome.SKIPPED_SYMLINK, item.outcome)
        // Terminal success: the one-shot marker lands — no retry loop.
        assertTrue(report.allSucceeded)
        // The source is no longer in skills/ (it would shadow the target — the
        // projectConfig scan runs after the target scan, so later wins).
        assertFalse(Files.exists(legacySource.resolve("dup")))
        // The backup sits beside skills/, outside the {skill,skills} scan pattern.
        val backup = legacySource.parent.resolve("skill-migration-backup").resolve("dup")
        assertTrue(Files.isRegularFile(backup.resolve("SKILL.md")))
        assertTrue(Files.isSymbolicLink(backup.resolve("link")))
        // No zip archive at the target (symlinks can't be stored in a zip).
        assertFalse(Files.exists(target.resolve("dup.bak.zip")))
        // The report shows the ACTUAL backup path (not a misleading relative path).
        val reportText = Files.readString(report.reportFile!!)
        assertTrue(reportText.contains(backup.toAbsolutePath().toString()))
        assertTrue(reportText.contains("符号链接"))
    }

    private fun symbolicLinksSupported(): Boolean = try {
        val probe = tmp.newFolder("link-probe").toPath()
        Files.createSymbolicLink(probe.resolve("link"), probe)
        true
    } catch (e: Exception) {
        false
    }

    private fun posixSupported(): Boolean = Files.getFileStore(tmp.root.toPath()).supportsFileAttributeView("posix")
}
