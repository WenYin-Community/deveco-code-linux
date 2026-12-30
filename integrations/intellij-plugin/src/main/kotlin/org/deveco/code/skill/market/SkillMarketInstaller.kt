package org.deveco.code.skill.market

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import org.deveco.code.acp.AcpClientService
import org.deveco.code.skill.SkillEntry
import org.deveco.code.skill.SkillInstaller
import org.deveco.code.skill.SkillStore
import org.deveco.code.skill.SkillType
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Install pipeline in two stages: [download] (network, background-safe) and
 * [installFromPackage] (pure disk); updates swap in two phases with rollback.
 */
internal object SkillMarketInstaller {
    private val log = Logger.getInstance(SkillMarketInstaller::class.java)

    class SkillMarketInstallException(val kind: SkillOpError, message: String) : Exception(message)

    /**
     * Download stage: checksum → zip → integrity verify, into [target] (temp
     * file or pending slot). [maxBytes] skips oversized packages (null return).
     */
    fun download(skill: MarketSkill, skillsRoot: Path, target: Path, maxBytes: Long? = null): PendingMeta? {
        val checksum = try {
            SkillMarketClient.fetchChecksum(skill.enName)
        } catch (e: Exception) {
            throw SkillMarketInstallException(SkillOpError.NETWORK, downloadMessage(e))
        }
        if (maxBytes != null && checksum.size > maxBytes) {
            log.info("Skill market auto-update skips '${skill.enName}': ${checksum.size} B exceeds the $maxBytes B cap")
            return null
        }
        try {
            SkillMarketClient.downloadZip(skill.enName, target, maxBytes)
        } catch (e: SkillMarketClient.PackageOverCapException) {
            // Same quiet-skip semantics as the checksum cap: the response carries
            // more than the cap (declared or streamed), so clean up any partial
            // file and skip quietly (Windows may keep the channel open mid-subscriber).
            runCatching { Files.deleteIfExists(target) }
                .onFailure { log.warn("Could not clean up the over-cap partial package for '${skill.enName}'", it) }
            log.info("Skill market auto-update skips '${skill.enName}': ${e.message}")
            return null
        } catch (e: Exception) {
            throw SkillMarketInstallException(SkillOpError.NETWORK, downloadMessage(e))
        }
        verifyZip(target, checksum)
        return PendingMeta(
            enName = skill.enName,
            version = skill.latestVersion ?: "",
            sha256 = checksum.sha256,
            size = checksum.size,
            skillsRoot = skillsRoot.toAbsolutePath().normalize().toString(),
            downloadedAt = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        )
    }

    /**
     * Install stage from an already-downloaded, checksum-verified package;
     * re-verifies locally, then lands on disk (two-phase swap when replacing).
     */
    fun installFromPackage(meta: PendingMeta, packagePath: Path, skillsRoot: Path, replace: Boolean): InstalledSkill {
        verifyZip(packagePath, MarketChecksum(meta.enName, meta.sha256, meta.size))
        // preview() validates the package; the name check stops installs under a different name.
        val preview = try {
            SkillInstaller.preview(packagePath)
        } catch (e: SkillInstaller.SkillImportException) {
            throw SkillMarketInstallException(SkillOpError.INVALID_PACKAGE, e.message ?: "Invalid skill package")
        }
        if (preview.name != meta.enName) {
            throw SkillMarketInstallException(
                SkillOpError.NAME_MISMATCH,
                "Package name '${preview.name}' does not match marketplace '${meta.enName}'",
            )
        }
        val destination = if (replace) {
            replaceAndInstall(packagePath, skillsRoot.resolve(meta.enName), skillsRoot)
        } else {
            try {
                SkillInstaller.install(packagePath, skillsRoot).location
            } catch (e: FileAlreadyExistsException) {
                throw SkillMarketInstallException(
                    SkillOpError.DUPLICATE_UNMANAGED,
                    e.message ?: "A skill with the same name already exists",
                )
            }
        }
        SkillMarketPendingStore.rememberRoot(skillsRoot)
        // The registry record is written by the CALLER (it owns the state service);
        // SkillInstaller.install returns the SKILL.md path, the skill dir is its parent.
        return InstalledSkill(meta.enName, meta.version, destination.parent ?: destination)
    }

    /** Deletes an installed marketplace skill from the global skills root. */
    fun deleteInstalled(project: Project, enName: String, skillsRoot: Path) {
        // Prefer the real list entry: it carries the bundled flag, so CLI-managed
        // skills are protected exactly like the "My"-tab delete path.
        val entry = SkillStore.listAll(project).firstOrNull { it.name == enName && it.type == SkillType.GLOBAL }
        if (entry != null) {
            if (entry.bundled) {
                throw SkillMarketInstallException(
                    SkillOpError.BUILTIN_CONFLICT,
                    "Skill '$enName' is a CLI-managed built-in and cannot be deleted here",
                )
            }
            // SkillStore.delete removes the directory tree, the enabled-state
            // entry, and refreshs/broadcasts every open project.
            SkillStore.delete(entry, project)
            return
        }
        val dir = skillsRoot.resolve(enName)
        val skillMd = dir.resolve("SKILL.md")
        if (!Files.isRegularFile(skillMd, LinkOption.NOFOLLOW_LINKS)) {
            throw SkillMarketInstallException(SkillOpError.DELETE_FAILED, "Skill '$enName' is not installed")
        }
        SkillStore.delete(SkillEntry(enName, skillMd, SkillType.GLOBAL, true, ""), project)
    }

    /** Exact size + timing-safe SHA256 comparison, mirroring deveco-cli's verify. */
    internal fun verifyZip(zip: Path, checksum: MarketChecksum) {
        val size = Files.size(zip)
        if (size != checksum.size) {
            throw SkillMarketInstallException(
                SkillOpError.VERIFY_FAILED,
                "Package size mismatch: expected ${checksum.size}, got $size",
            )
        }
        val actual = sha256(zip)
        val expected = checksum.sha256.lowercase().toByteArray(Charsets.US_ASCII)
        if (!MessageDigest.isEqual(actual.toByteArray(Charsets.US_ASCII), expected)) {
            throw SkillMarketInstallException(SkillOpError.VERIFY_FAILED, "Package SHA256 mismatch")
        }
    }

    /** Old dir renamed aside → install new → rotate the aside into the cache-side rollback; rollback on failure. */
    private fun replaceAndInstall(zip: Path, targetDir: Path, skillsRoot: Path): Path {
        val backup = targetDir.resolveSibling(".${targetDir.fileName}.update-${UUID.randomUUID()}")
        Files.move(targetDir, backup)
        try {
            val destination = SkillInstaller.install(zip, skillsRoot).location
            rotateRollback(targetDir, backup)
            return destination
        } catch (e: Exception) {
            runCatching { if (Files.isDirectory(backup)) Files.move(backup, targetDir, StandardCopyOption.ATOMIC_MOVE) }
                .recoverCatching { Files.move(backup, targetDir) }
                .onFailure { log.warn("Could not roll back '${targetDir.fileName}' after a failed update", it) }
            throw e
        }
    }

    /**
     * Keeps the pre-update version under the PENDING CACHE (`rollback/<enName>/`),
     * never the skills root — the backend would discover it AS the skill.
     */
    private fun rotateRollback(targetDir: Path, backup: Path) {
        val rollback = SkillMarketPendingStore.rollbackDir(targetDir.fileName.toString())
        runCatching {
            Files.createDirectories(rollback.parent)
            if (Files.isDirectory(backup, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(backup, rollback, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }
        }
            .recoverCatching {
                if (Files.isDirectory(backup)) Files.move(backup, rollback, StandardCopyOption.REPLACE_EXISTING)
            }
            .onFailure {
                log.warn("Could not rotate the rollback keepsake for '${targetDir.fileName}'", it)
                runCatching { deleteTree(backup) }
            }
    }

    /** Refreshes every open project's backend so new/deleted skills load. */
    internal fun refreshBackends() {
        for (p in ProjectManager.getInstance().openProjects) {
            runCatching { p.getService(AcpClientService::class.java)?.refreshInstanceConfig() }
                .onFailure { log.warn("Skill instance refresh failed in ${p.name}", it) }
            SkillStore.notifyChanged(p)
        }
    }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun deleteTree(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(root).use { paths ->
            for (path in paths.sorted(Comparator.reverseOrder())) Files.deleteIfExists(path)
        }
    }

    private fun downloadMessage(e: Exception): String = (e.message ?: e.javaClass.simpleName) + ". ${ioHint(e)}"

    private fun ioHint(e: Exception): String = when (e) {
        is IOException -> "Please check your network/proxy settings and retry"
        else -> "Please retry"
    }
}
