package org.deveco.code.skill.market

import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.deveco.code.util.opencodeConfigDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.regex.Pattern

/**
 * Pending-package store: the download cache is the single source of pending
 * truth (layout per interface doc §7); pure disk, zero network, atomic writes.
 */
internal object SkillMarketPendingStore {
    private val log = Logger.getInstance(SkillMarketPendingStore::class.java)

    private val SAFE_NAME = Regex("[A-Za-z0-9._-]+")
    private val SWAP_BACKUP_NAME = Pattern.compile("^\\..+\\.update-[0-9A-Za-z-]+$")
    private val IMPORT_STAGING_NAME = Pattern.compile("^\\..+\\.import-[0-9A-Za-z-]+$")
    private val LEGACY_ROLLBACK_NAME = Regex("^\\..+\\.rollback$")
    private const val BUILTIN_SNAPSHOT = "builtin-snapshot.json"
    private const val LAST_CHECK = "last-check.json"
    private const val ROOTS = "roots.json"

    /** Test seam: overrides the cache-root derivation. */
    internal var cacheRootForTest: Path? = null

    val cacheRoot: Path
        get() = (cacheRootForTest ?: opencodeConfigDir.resolve("skill-market-cache"))
            .toAbsolutePath().normalize()

    /** The in-flight download slot for [enName] (`.zip.tmp`, swept at startup). */
    fun downloadSlot(enName: String): Path = cacheRoot.resolve("${safe(enName)}.zip.tmp")

    fun zipPath(enName: String): Path = cacheRoot.resolve("${safe(enName)}.zip")

    /**
     * The previous-version keepsake lives under the CACHE, never the skills
     * root — the backend would discover a skills-root keepsake AS the skill.
     */
    fun rollbackDir(enName: String): Path = cacheRoot.resolve("rollback").resolve(safe(enName))

    private fun metaPath(enName: String): Path = cacheRoot.resolve("${safe(enName)}.json")

    private fun safe(enName: String): String {
        require(SAFE_NAME.matches(enName) && enName != "." && enName != "..") {
            "Illegal marketplace skill name: $enName"
        }
        return enName
    }

    // ---- pending entries ----

    /** Sidecar metadata, or null when absent/unparseable. Does not check the zip. */
    fun readMeta(enName: String): PendingMeta? {
        val file = metaPath(enName)
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            parseMeta(Json.parseToJsonElement(Files.readString(file)).jsonObject)
        } catch (e: Exception) {
            log.warn("Skill market pending meta is unreadable for '$enName'", e)
            null
        }
    }

    /** All metas whose zip exists (cheap check; sha verification is at consume/sweep). */
    fun list(): List<PendingMeta> {
        val root = cacheRoot
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val result = mutableListOf<PendingMeta>()
        try {
            Files.list(root).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".json") }.forEach { file ->
                    val name = file.fileName.toString().removeSuffix(".json")
                    if (name == BUILTIN_SNAPSHOT.removeSuffix(".json") ||
                        name == LAST_CHECK.removeSuffix(".json") ||
                        name == ROOTS.removeSuffix(".json")
                    ) {
                        return@forEach
                    }
                    if (!Files.isRegularFile(zipPath(name), LinkOption.NOFOLLOW_LINKS)) return@forEach
                    readMeta(name)?.let { result.add(it) }
                }
            }
        } catch (e: Exception) {
            log.warn("Skill market pending listing failed", e)
        }
        return result
    }

    /**
     * Atomically lands a downloaded package (one slot per enName); zip first,
     * then meta, so a crash mid-commit never yields a consumable half-entry.
     */
    fun commit(enName: String, meta: PendingMeta) {
        val slot = downloadSlot(enName)
        val zip = zipPath(enName)
        if (!Files.isRegularFile(slot, LinkOption.NOFOLLOW_LINKS)) {
            throw IllegalStateException("Download slot for '$enName' is missing at commit")
        }
        Files.createDirectories(cacheRoot)
        moveReplace(slot, zip)
        val metaTmp = cacheRoot.resolve("${safe(enName)}.json.tmp")
        Files.writeString(metaTmp, metaJson(meta))
        moveReplace(metaTmp, metaPath(enName))
    }

    /** Deletes the package, sidecar and any tmp leftovers for [enName]. */
    fun remove(enName: String) {
        val root = cacheRoot
        for (suffix in listOf(".zip", ".json", ".zip.tmp", ".json.tmp")) {
            runCatching { Files.deleteIfExists(root.resolve("${safe(enName)}$suffix")) }
                .onFailure { log.warn("Could not delete pending '$enName$suffix'", it) }
        }
    }

    /**
     * Strict variant of [remove] for invalidate-before-install paths: a delete
     * failure THROWS instead of being swallowed — a superseded package that
     * survives here can roll a newer install back after a crash (a locked file
     * surfaces to the user as a clear IO error to resolve and retry).
     */
    fun removeStrict(enName: String) {
        val root = cacheRoot
        val failures = mutableListOf<String>()
        for (suffix in listOf(".zip", ".json", ".zip.tmp", ".json.tmp")) {
            try {
                Files.deleteIfExists(root.resolve("${safe(enName)}$suffix"))
            } catch (e: Exception) {
                failures.add("$enName$suffix (${e.message})")
            }
        }
        if (failures.isNotEmpty()) {
            throw IOException(
                "Could not invalidate the superseded pending package for '$enName': ${failures.joinToString()}",
            )
        }
    }

    /**
     * Deletes the rollback keepsake — UNINSTALL paths only (consuming a
     * pending just rotated a fresh keepsake into place).
     */
    fun removeRollback(enName: String) {
        runCatching {
            val rollback = rollbackDir(enName)
            if (Files.exists(rollback, LinkOption.NOFOLLOW_LINKS)) deleteTree(rollback)
        }.onFailure { log.warn("Could not delete the rollback keepsake for '$enName'", it) }
    }

    /** Local re-verification of a cached package against its download-time checksum. */
    fun verify(meta: PendingMeta): Boolean {
        val zip = zipPath(meta.enName)
        if (!Files.isRegularFile(zip, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            SkillMarketInstaller.verifyZip(zip, MarketChecksum(meta.enName, meta.sha256, meta.size))
            true
        } catch (e: Exception) {
            log.warn("Skill market pending package failed verification for '${meta.enName}'", e)
            false
        }
    }

    // ---- startup sweep ----

    /**
     * Startup cleanup: tmp files, half-committed pairs, interrupted swap
     * backups/staging, legacy keepsakes; [isSkillAlive] orphans the keepsakes.
     */
    fun sweep(
        skillsRoots: Collection<Path>,
        isBusy: (String) -> Boolean = { false },
        isSkillAlive: (String) -> Boolean = { true },
    ) {
        try {
            if (!Files.isDirectory(cacheRoot, LinkOption.NOFOLLOW_LINKS)) return
            Files.list(cacheRoot).use { stream ->
                stream.forEach { file ->
                    val name = file.fileName.toString()
                    when {
                        name.endsWith(".tmp") -> runCatching { Files.deleteIfExists(file) }

                        name.endsWith(".zip") -> {
                            val enName = name.removeSuffix(".zip")
                            if (readMeta(enName) == null) {
                                runCatching { Files.deleteIfExists(file) }
                            }
                        }

                        name.endsWith(".json") -> {
                            val enName = name.removeSuffix(".json")
                            if (enName !in
                                setOf(
                                    BUILTIN_SNAPSHOT.removeSuffix(".json"),
                                    LAST_CHECK.removeSuffix(".json"),
                                    ROOTS.removeSuffix(".json"),
                                ) &&
                                !Files.isRegularFile(zipPath(enName), LinkOption.NOFOLLOW_LINKS)
                            ) {
                                runCatching { Files.deleteIfExists(file) }
                            }
                        }
                    }
                }
            }
            for (root in skillsRoots.distinct()) {
                sweepSwapBackups(root, isBusy)
            }
            sweepOrphanRollbacks(isSkillAlive)
        } catch (e: Exception) {
            log.warn("Skill market pending sweep failed", e)
        }
    }

    /** Deletes `rollback/<enName>` keepsakes whose skill is gone (see [sweep]). */
    private fun sweepOrphanRollbacks(isSkillAlive: (String) -> Boolean) {
        val rollbackRoot = cacheRoot.resolve("rollback")
        if (!Files.isDirectory(rollbackRoot, LinkOption.NOFOLLOW_LINKS)) return
        try {
            for (dir in Files.list(rollbackRoot).use { it.toList() }) {
                val enName = dir.fileName.toString()
                if (isSkillAlive(enName)) continue
                log.info("Skill market sweep: deleting orphan rollback keepsake for '$enName'")
                runCatching { deleteTree(dir) }
                    .onFailure { log.warn("Could not delete orphan rollback '$enName'", it) }
            }
        } catch (e: Exception) {
            log.warn("Skill market orphan-rollback sweep failed", e)
        }
    }

    private fun sweepSwapBackups(root: Path, isBusy: (String) -> Boolean) {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return
        try {
            // One listing, three passes — the directory stream is single-use.
            val children = Files.list(root).use { it.toList() }
            for (backup in children.filter { SWAP_BACKUP_NAME.matcher(it.fileName.toString()).matches() }) {
                // ".<enName>.update-<uuid>" → "<enName>"
                val target = backup.fileName.toString().removePrefix(".")
                    .substringBeforeLast(".update-")
                if (target.isEmpty() || isBusy(target)) continue
                val targetDir = root.resolve(target)
                runCatching {
                    if (Files.isDirectory(targetDir, LinkOption.NOFOLLOW_LINKS)) {
                        deleteTree(backup)
                    } else {
                        moveReplace(backup, targetDir)
                    }
                }.onFailure { log.warn("Could not settle swap backup '${backup.fileName}'", it) }
            }
            // First-install staging from an interrupted import: an incomplete copy — always drop.
            for (staging in children.filter { IMPORT_STAGING_NAME.matcher(it.fileName.toString()).matches() }) {
                // ".<enName>.import-<uuid>" → "<enName>"
                val target = staging.fileName.toString().removePrefix(".")
                    .substringBeforeLast(".import-")
                if (target.isEmpty() || isBusy(target)) continue
                runCatching { deleteTree(staging) }
                    .onFailure { log.warn("Could not drop import staging '${staging.fileName}'", it) }
            }
            // Legacy keepsakes from the old layout (dot-rollback under the
            // skills root) are discoverable by the backend and must go.
            for (legacy in children.filter { LEGACY_ROLLBACK_NAME.matches(it.fileName.toString()) }) {
                runCatching { deleteTree(legacy) }
                    .onFailure { log.warn("Could not delete legacy rollback '${legacy.fileName}'", it) }
            }
        } catch (e: Exception) {
            log.warn("Skill market swap-backup sweep failed under $root", e)
        }
    }

    // ---- roots / throttle / builtin snapshot ----

    /** Persists the live skills root (updated at every download and successful install). */
    fun rememberRoot(skillsRoot: Path) {
        try {
            Files.createDirectories(cacheRoot)
            writeJson(ROOTS, buildJsonObject { put("skillsRoot", skillsRoot.toString()) })
        } catch (e: Exception) {
            log.warn("Could not persist the skills root", e)
        }
    }

    /**
     * The last skills root a download or install actually ran against
     * ([ROOTS]), or null when never written/unreadable. The one root authority
     * available BEFORE the backend is up.
     */
    fun rememberedRoot(): Path? = try {
        val file = cacheRoot.resolve(ROOTS)
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            null
        } else {
            Json.parseToJsonElement(Files.readString(file)).jsonObject.str("skillsRoot")?.let { Path.of(it) }
        }
    } catch (e: Exception) {
        log.warn("Could not read the persisted skills root", e)
        null
    }

    /** Roots the sweep can use: every pending meta's root plus the remembered one. */
    fun knownRoots(): List<Path> {
        val roots = mutableListOf<Path>()
        list().forEach { runCatching { roots.add(Path.of(it.skillsRoot)) } }
        rememberedRoot()?.let { roots.add(it) }
        return roots.distinct()
    }

    /** Root reconcile: pendings recorded against a moved root would install into a dead directory. */
    fun dropStaleRooted(liveRoot: Path) {
        for (meta in list()) {
            val metaRoot = runCatching { Path.of(meta.skillsRoot).toAbsolutePath().normalize() }.getOrNull()
            if (metaRoot != null && metaRoot != liveRoot.toAbsolutePath().normalize()) {
                log.warn("Dropping pending '${meta.enName}': recorded root ${meta.skillsRoot} != live root $liveRoot")
                remove(meta.enName)
            }
        }
    }

    /** Throttle: true when the last background check lies beyond [throttleMs]. */
    fun shouldCheck(
        nowMillis: Long = System.currentTimeMillis(),
        throttleMs: Long = SkillMarketConfig.CHECK_THROTTLE_MS,
    ): Boolean {
        if (throttleMs <= 0) return true
        return try {
            val file = cacheRoot.resolve(LAST_CHECK)
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return true
            val last = Json.parseToJsonElement(Files.readString(file)).jsonObject.long("checkedAt") ?: return true
            nowMillis - last >= throttleMs
        } catch (e: Exception) {
            log.warn("Could not read the last skill market check time", e)
            true
        }
    }

    fun markChecked(nowMillis: Long = System.currentTimeMillis()) {
        try {
            Files.createDirectories(cacheRoot)
            writeJson(LAST_CHECK, buildJsonObject { put("checkedAt", nowMillis) })
        } catch (e: Exception) {
            log.warn("Could not persist the last skill market check time", e)
        }
    }

    /** Deny-list captured at download time (the pre-spawn apply cannot ask the backend). */
    fun saveBuiltinSnapshot(names: Set<String>) {
        try {
            // The CLI always ships built-ins, so an empty set means the fetch failed;
            // persisting it would arm the offline guard with nothing.
            if (names.isEmpty()) return
            Files.createDirectories(cacheRoot)
            writeJson(
                BUILTIN_SNAPSHOT,
                buildJsonObject {
                    put("names", JsonArray(names.sorted().map { JsonPrimitive(it) }))
                },
            )
        } catch (e: Exception) {
            log.warn("Could not persist the builtin snapshot", e)
        }
    }

    fun builtinSnapshot(): Set<String> {
        return try {
            val file = cacheRoot.resolve(BUILTIN_SNAPSHOT)
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return emptySet()
            Json.parseToJsonElement(Files.readString(file)).jsonObject
                .array("names").orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .toSet()
        } catch (e: Exception) {
            log.warn("Could not read the builtin snapshot", e)
            emptySet()
        }
    }

    // ---- helpers ----

    private fun writeJson(name: String, json: JsonObject) {
        val tmp = cacheRoot.resolve("$name.tmp")
        Files.writeString(tmp, json.toString())
        moveReplace(tmp, cacheRoot.resolve(name))
    }

    private fun moveReplace(from: Path, to: Path) {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun metaJson(meta: PendingMeta): String = buildJsonObject {
        put("enName", meta.enName)
        put("version", meta.version)
        put("sha256", meta.sha256)
        put("size", meta.size)
        put("skillsRoot", meta.skillsRoot)
        put("downloadedAt", meta.downloadedAt)
    }.toString()

    private fun parseMeta(root: JsonObject): PendingMeta? {
        val enName = root.str("enName") ?: return null
        return PendingMeta(
            enName = enName,
            version = root.str("version") ?: "",
            sha256 = root.str("sha256") ?: "",
            size = root.long("size") ?: 0L,
            skillsRoot = root.str("skillsRoot") ?: "",
            downloadedAt =
            root.str("downloadedAt") ?: OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        )
    }

    private fun JsonObject.str(key: String): String? = this[key]
        ?.takeIf { it is JsonPrimitive }?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.long(key: String): Long? {
        val primitive = this[key]?.takeIf { it is JsonPrimitive }?.jsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.contentOrNull?.toLongOrNull()
    }

    private fun JsonObject.array(key: String): List<kotlinx.serialization.json.JsonElement>? =
        (this[key] as? kotlinx.serialization.json.JsonArray)?.toList()

    private fun deleteTree(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(root).use { paths ->
            for (path in paths.sorted(Comparator.reverseOrder())) Files.deleteIfExists(path)
        }
    }
}
