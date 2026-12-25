package org.deveco.code.skill.market

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/** buildSources: which locations the one-shot migration reads as legacy skills. */
class ProjectSkillMigrationSourcesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val projectRoot: Path by lazy { tmp.newFolder("project").toPath() }

    private fun paths(projectConfig: Path?, worktree: Path?): DevEcoHttpApi.CodePaths = DevEcoHttpApi.CodePaths(
        home = null,
        config = null,
        projectConfig = projectConfig?.toString(),
        worktree = worktree?.toString(),
        directory = projectRoot.toString(),
    )

    @Test
    fun `project opened at the worktree root keeps the worktree source (same-dir skip path)`() {
        val projectConfig = tmp.newFolder("projectConfig").toPath().resolve(".deveco")
        Files.createDirectories(projectConfig.resolve("skills"))
        val worktreeSkills = projectRoot.resolve(".deveco").resolve("skills")
        Files.createDirectories(worktreeSkills)

        val sources = ProjectSkillMigration.buildSources(paths(projectConfig, projectRoot), projectRoot.toString())

        assertEquals(listOf(projectConfig.resolve("skills"), worktreeSkills), sources)
    }

    @Test
    fun `a project opened in a subdirectory leaves the repository-root skills in place`() {
        val projectConfig = tmp.newFolder("projectConfig").toPath().resolve(".deveco")
        val repoRoot = tmp.newFolder("repo").toPath()
        val subdir = repoRoot.resolve("entry")
        Files.createDirectories(subdir)
        Files.createDirectories(projectConfig.resolve("skills"))
        Files.createDirectories(repoRoot.resolve(".deveco").resolve("skills"))

        val sources = ProjectSkillMigration.buildSources(paths(projectConfig, repoRoot), subdir.toString())

        // Only the projectConfig is a legacy source; the repository-root skills
        // stay where they are — every project finds them by walking up to the root.
        assertEquals(listOf(projectConfig.resolve("skills")), sources)
    }

    @Test
    fun `a symlink-aliased worktree still equals the opened project root`() {
        Assume.assumeTrue(symbolicLinksSupported())
        val projectConfig = tmp.newFolder("projectConfig").toPath().resolve(".deveco")
        Files.createDirectories(projectConfig.resolve("skills"))
        val worktreeSkills = projectRoot.resolve(".deveco").resolve("skills")
        Files.createDirectories(worktreeSkills)
        val alias = tmp.newFolder("alias-parent").toPath().resolve("root-alias")
        Files.createSymbolicLink(alias, projectRoot)

        val sources = ProjectSkillMigration.buildSources(paths(projectConfig, alias), projectRoot.toString())

        // The source carries the ALIAS path string; compare by identity, not by
        // Path.equals (the alias and real paths are different Path objects).
        assertTrue(sources.any { ProjectSkillMigrator.isSameDirectory(it, worktreeSkills) })
    }

    private fun symbolicLinksSupported(): Boolean = try {
        val probe = tmp.newFolder("link-probe").toPath()
        Files.createSymbolicLink(probe.resolve("link"), probe)
        true
    } catch (e: Exception) {
        false
    }
}
