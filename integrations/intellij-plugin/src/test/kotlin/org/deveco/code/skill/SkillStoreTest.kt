package org.deveco.code.skill

import com.intellij.openapi.application.ApplicationManager
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.acp.SharedAcpBackend
import java.nio.file.Files
import java.nio.file.Path

/**
 * Platform-fixture unit tests for [SkillStore] against a disconnected backend:
 * SKILL.md description extraction, the local enabled-state stores (built-in
 * always on; project state in `.idea/deveco-skill-state.properties`; global
 * state in the user-level [GlobalSkillStateService]), deletion of project
 * skills, the on-disk project-skill directory scan, and the `/` invoke list
 * filter. HTTP-coupled paths (listAll/importSkill) are covered by the
 * backend integration, not here.
 */
class SkillStoreTest : LightPlatformTestCase() {

    private lateinit var service: AcpClientService

    override fun setUp() {
        super.setUp()
        val project = getProject()
        Files.deleteIfExists(Path.of(project.basePath!!, ".idea", "deveco-skill-state.properties"))
        (ApplicationManager.getApplication() as ComponentManagerImpl).replaceServiceInstance(
            SharedAcpBackend::class.java,
            SharedAcpBackend(),
            testRootDisposable,
        )
        // The test platform does not load plugin.xml's descriptor-registered
        // services, so the user-level global skill state service must be
        // registered explicitly.
        (ApplicationManager.getApplication() as ComponentManagerImpl).replaceServiceInstance(
            GlobalSkillStateService::class.java,
            GlobalSkillStateService(),
            testRootDisposable,
        )
        service = AcpClientService(project)
        (project as ComponentManagerImpl).replaceServiceInstance(
            AcpClientService::class.java,
            service,
            testRootDisposable,
        )
    }

    private fun writeSkill(dir: String, name: String, manifest: String, projectDir: String = ".deveco/skills"): Path {
        val skillDir = Path.of(getProject().basePath!!, projectDir, name)
        Files.createDirectories(skillDir)
        val skillMd = skillDir.resolve("SKILL.md")
        Files.writeString(skillMd, manifest)
        return skillMd
    }

    private fun entry(
        name: String,
        scope: DevEcoHttpApi.SkillScope,
        location: String = "memory://$name",
        description: String = "desc of $name",
    ) = DevEcoHttpApi.SkillEntry(name, description, location, scope, true)

    // --- extractDescription ---

    fun testExtractDescriptionPrefersFrontmatter() {
        val file = writeSkill("extract", "e1", "---\nname: e1\ndescription: Frontmatter wins\n---\n\n# Heading\n")

        assertEquals("Frontmatter wins", SkillStore.extractDescription(file))
    }

    fun testExtractDescriptionUnquotesAndFallsBackToFirstLine() {
        val quoted = writeSkill("extract", "e2", "---\ndescription: 'single quoted'\n---\n\nbody\n")
        val bare = writeSkill("extract", "e3", "# First heading\nSome body text.\n")

        assertEquals("single quoted", SkillStore.extractDescription(quoted))
        assertEquals("First heading", SkillStore.extractDescription(bare))
    }

    fun testExtractDescriptionOfEmptyFileIsEmpty() {
        val file = writeSkill("extract", "e4", "")

        assertEquals("", SkillStore.extractDescription(file))
    }

    // --- enabled state ---

    fun testBuiltinSkillIsAlwaysEnabled() {
        assertTrue(SkillStore.isSkillEnabled("never-configured", SkillType.BUILTIN, getProject()))
    }

    fun testProjectSkillEnabledStateIsNoLongerManaged() {
        val stateFile = Path.of(getProject().basePath!!, ".idea", "deveco-skill-state.properties")

        // Project-level skills are retired from the UI: setEnabled is a no-op
        // and the legacy properties file is neither created nor consulted.
        SkillStore.setEnabled("proj-persist", SkillType.PROJECT, false, getProject())

        assertFalse(Files.exists(stateFile))
        assertTrue(SkillStore.isSkillEnabled("proj-persist", SkillType.PROJECT, getProject()))
    }

    fun testGlobalSkillEnabledStateLivesAtUserLevel() {
        SkillStore.setEnabled("glob-user-level", SkillType.GLOBAL, false, getProject())

        assertFalse(SkillStore.isSkillEnabled("glob-user-level", SkillType.GLOBAL, getProject()))
        assertFalse(GlobalSkillStateService.getInstance().isEnabled("glob-user-level"))

        GlobalSkillStateService.getInstance().remove("glob-user-level")

        // No entry means the default: enabled.
        assertTrue(SkillStore.isSkillEnabled("glob-user-level", SkillType.GLOBAL, getProject()))
    }

    // --- delete ---

    fun testDeleteIgnoresProjectSkills() {
        val skillMd = writeSkill("delete", "del-me", "---\nname: del-me\ndescription: x\n---\n\nbody\n")
        val doomed = SkillEntry("del-me", skillMd, SkillType.PROJECT, false, "x")

        // Project-level skills are retired from the UI: deleting one from the
        // (no longer reachable) project scope is a defensive no-op — the
        // on-disk layout is owned by the legacy migration instead.
        SkillStore.delete(doomed, getProject(), refresh = false)

        assertTrue(Files.isRegularFile(skillMd))
    }

    fun testDeleteIgnoresBuiltinSkills() {
        val skillMd = writeSkill("delete", "builtin-keep", "body")
        val builtin = SkillEntry("builtin-keep", skillMd, SkillType.BUILTIN, true, "x")

        SkillStore.delete(builtin, getProject(), refresh = false)

        assertTrue(Files.isRegularFile(skillMd))
    }

    // --- targetExists / disk scan ---

    fun testTargetExistsOnlyResolvesTheGlobalScope() {
        writeSkill("target", "exists-on-disk", "body")

        // Project scopes are retired from the UI, so only GLOBAL resolves to
        // a real directory; a project-dir skill with the same name is not a
        // duplicate for the (global-only) import flow.
        assertFalse(SkillStore.targetExists("exists-on-disk", SkillType.PROJECT, getProject()))
        assertFalse(SkillStore.targetExists("missing-on-disk", SkillType.PROJECT, getProject()))
    }

    fun testDiskUserSkillEntriesScanProjectSkillDir() {
        val skillMd = writeSkill(
            "scan",
            "scan-me",
            "---\nname: scan-me\ndescription: Scanned skill\n---\n\nbody\n",
        )

        val entries = SkillStore.diskUserSkillEntries(getProject(), service, emptyList())

        val scanned = entries.firstOrNull { it.name == "scan-me" }
        assertNotNull(scanned)
        assertEquals(DevEcoHttpApi.SkillScope.PROJECT, scanned!!.scope)
        assertEquals(skillMd, Path.of(scanned.location))
        assertEquals("Scanned skill", scanned.description)
    }

    // --- filterSlashSkills ---

    fun testPackagedGlobalSkillNeedsNoDiskCopyAndCannotBeDeleted() {
        val skillMd = writeSkill("package", "packaged", "body", "dist/skill")
        val packaged = entry("packaged", DevEcoHttpApi.SkillScope.GLOBAL, skillMd.toString()).copy(bundled = true)
        val row = SkillEntry("packaged", skillMd, SkillType.GLOBAL, true, "description", bundled = true)
        SkillStore.delete(row, getProject(), refresh = false)
        assertTrue(Files.isRegularFile(skillMd))
        assertEquals(listOf(packaged), SkillStore.filterSlashSkills(listOf(packaged), emptyList(), getProject()))
        SkillStore.setEnabled("packaged", SkillType.GLOBAL, false, getProject())
        assertTrue(SkillStore.filterSlashSkills(listOf(packaged), emptyList(), getProject()).isEmpty())
    }

    fun testFilterSlashSkillsKeepsBuiltinsAndLoadedSelectedUserSkills() {
        val builtin = entry("b-keep", DevEcoHttpApi.SkillScope.BUILTIN)
        val backendUser = entry("u-loaded", DevEcoHttpApi.SkillScope.PROJECT)
        val diskUser = entry("u-loaded", DevEcoHttpApi.SkillScope.PROJECT, location = "disk://u-loaded")

        val kept = SkillStore.filterSlashSkills(listOf(builtin, backendUser), listOf(diskUser), getProject())

        assertEquals(listOf("b-keep", "u-loaded"), kept.map { it.name })
        assertEquals(DevEcoHttpApi.SkillScope.BUILTIN, kept[0].scope)
    }

    fun testFilterSlashSkillsDropsUnloadedOrDisabledUserSkills() {
        // GLOBAL keeps a managed enabled toggle; PROJECT entries only survive
        // via the on-disk scan and their legacy preference file.
        val loadedButDisabled = entry("u-off", DevEcoHttpApi.SkillScope.GLOBAL)
        SkillStore.setEnabled("u-off", SkillType.GLOBAL, false, getProject())
        val notLoaded = entry("u-ghost", DevEcoHttpApi.SkillScope.PROJECT)

        val kept = SkillStore.filterSlashSkills(
            backend = listOf(loadedButDisabled),
            disk = listOf(
                entry("u-off", DevEcoHttpApi.SkillScope.GLOBAL, location = "disk://u-off"),
                notLoaded,
            ),
            project = getProject(),
        )

        assertTrue(kept.none { it.name == "u-off" || it.name == "u-ghost" })
    }

    fun testFilterSlashSkillsDeduplicatesByNamePreferringBuiltin() {
        val builtin = entry("dup", DevEcoHttpApi.SkillScope.BUILTIN)
        val projectCopy = entry("dup", DevEcoHttpApi.SkillScope.PROJECT, location = "disk://dup")

        val kept = SkillStore.filterSlashSkills(listOf(builtin), listOf(projectCopy), getProject())

        assertEquals(1, kept.size)
        assertEquals(DevEcoHttpApi.SkillScope.BUILTIN, kept.single().scope)
    }
}
