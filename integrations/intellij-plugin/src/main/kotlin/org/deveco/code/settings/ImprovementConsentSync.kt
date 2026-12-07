package org.deveco.code.settings

import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.deveco.code.migration.FlockKit
import org.deveco.code.util.devecoStorageRoot
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Plugin-side bridge to the CLI's account-scoped improvement consent
 * (`<storageRoot>/state/improvement-consent.json`).
 *
 * The CLI gates improvement data on this file, not on kv.json. This object writes
 * the account record directly so the switch works without any CLI endpoint and
 * without a connected backend — the only prerequisite is a readable token.enc.
 * A fresh explicit choice (settings toggle or login checkbox) always force-overwrites.
 *
 * Correctness guarantees (review-driven):
 * - **Latest-wins ordering**: every force write (settings [push], migration
 *   [pushMigrated], [flush]) runs on a single-thread [writer], so rapid toggles land
 *   in submission order and the last user action wins.
 * - **Monotonic generation**: each write bumps [generation]; the settings page only
 *   lets the latest operation's refresh/failure callback touch the UI, so a stale
 *   read or an old failure cannot revert a newer choice.
 * - **Migration never goes stale**: the migrator force-writes the login choice and
 *   always retires the legacy property (unless the write failed), and an in-flight
 *   guard prevents a duplicate stale submission after a timeout.
 * - **Durable signed-out choice**: a signed-out choice is persisted to [pendingFile]
 *   with a timestamp; [flush] applies it only while no newer consent record exists,
 *   so a leftover pending can never replay over a newer choice.
 * - **Visible failure**: [push] reports [PushResult.FAILED] (including a failed
 *   pending write) so the settings page rolls back and the migrator keeps the property.
 *
 * Pieces ported from CLI/host code so the on-disk contract stays byte-compatible:
 * [readUserId] (read-only LocalCrypto: KEK -> DEK -> token.enc -> JWT) and the
 * consent store under the CLI's Flock lock (`improvement-consent:<file>`).
 *
 * Caveat: the CLI caches consent per process (30s TTL), so a direct write takes
 * effect within that window rather than instantly.
 */
internal object ImprovementConsentSync {
    private val log = Logger.getInstance(ImprovementConsentSync::class.java)

    /** consent is null when undecided; loggedIn=false when no account is readable. */
    data class ConsentState(val consent: String?, val loggedIn: Boolean)

    /** Force-write outcome. SIGNED_OUT persists a pending choice; FAILED must roll back (settings). */
    enum class PushResult { WRITTEN, SIGNED_OUT, FAILED }

    private data class Pending(val granted: Boolean, val at: Long)

    // Serializes all force writes so the last submitted user action wins (latest-wins).
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deveco-consent-writer").apply { isDaemon = true }
    }

    // Bumped on every write; lets the UI reject stale refresh/failure callbacks.
    private val generation = AtomicLong(0)

    @Volatile
    private var cached: ConsentState? = null

    @Volatile
    private var pendingMirror: Boolean? = null

    fun cachedState(): ConsentState? = cached

    fun currentGeneration(): Long = generation.get()

    /** The persisted signed-out choice, if any; for the settings UI's signed-out display. */
    fun pendingChoice(): Boolean? = pendingMirror

    /**
     * Settings-page apply: force-write the account record (latest-wins via [writer]).
     * [onResult] receives the outcome and this write's generation, on the writer thread;
     * the caller marshals UI updates to the EDT and only applies them if still latest.
     */
    fun push(granted: Boolean, onResult: (PushResult, Long) -> Unit) = submitPush(granted, devecoStorageRoot, onResult)

    internal fun submitPush(granted: Boolean, root: Path, onResult: (PushResult, Long) -> Unit) {
        writer.execute {
            val result = pushSync(granted, root)
            onResult(result, generation.get())
        }
    }

    /** Retries a persisted signed-out choice once an account is readable (backend connect). */
    fun flush() {
        writer.execute { flushSync(devecoStorageRoot) }
    }

    fun refresh(): ConsentState? = refresh(devecoStorageRoot)

    /**
     * Migration of the legacy IDE login-checkbox property: force-write like the settings
     * page (the login checkbox is an explicit user choice), serialized on [writer] so a
     * later settings change still wins. A failed write (including a failed pending write)
     * reports FAILED so the migrator keeps the legacy property for the next launch.
     */
    fun pushMigrated(granted: Boolean, root: Path, onResult: (PushResult) -> Unit) {
        writer.execute { onResult(pushSync(granted, root)) }
    }

    fun hasPending(root: Path): Boolean = Files.isRegularFile(pendingFile(root.resolve("state")))

    // ── synchronous core (also the test seam: inject a temporary storage root) ──────

    internal fun pushSync(granted: Boolean, root: Path): PushResult {
        generation.incrementAndGet()
        val state = root.resolve("state")
        val userId = readUserId(root.resolve("config"))
        if (userId == null) {
            // Signed out: the choice must be durably persisted, else report failure so the
            // settings page rolls back and the migrator keeps the legacy property.
            return if (writePending(state, granted)) PushResult.SIGNED_OUT else PushResult.FAILED
        }
        return if (writeConsent(state, userId, granted)) {
            clearPending(state)
            cached = ConsentState(if (granted) "granted" else "declined", true)
            PushResult.WRITTEN
        } else {
            PushResult.FAILED
        }
    }

    internal fun flushSync(root: Path) {
        val state = root.resolve("state")
        val userId = readUserId(root.resolve("config")) ?: return
        val pending = readPending(state) ?: return
        // A newer explicit consent record supersedes a leftover pending: never replay it.
        val consentAt = readConsentAt(state, userId)
        if (consentAt != null && consentAt > pending.at) {
            clearPending(state)
            return
        }
        if (writeConsent(state, userId, pending.granted)) {
            clearPending(state)
            cached = ConsentState(if (pending.granted) "granted" else "declined", true)
        }
    }

    internal fun refresh(root: Path): ConsentState? {
        val stateDir = root.resolve("state")
        pendingMirror = readPending(stateDir)?.granted
        val userId = readUserId(root.resolve("config"))
        val result = if (userId == null) {
            ConsentState(null, false)
        } else {
            ConsentState(readConsent(stateDir, userId), true)
        }
        cached = result
        return result
    }

    // ── consent file store ───────────────────────────────────────────────────────

    private fun consentFile(state: Path): Path = state.resolve("improvement-consent.json")

    private fun fingerprint(userId: String): String =
        MessageDigest.getInstance("SHA-256").digest(userId.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.substring(0, 16)

    /** Force write: always overwrites the account record (the user's explicit latest choice). */
    internal fun writeConsent(state: Path, userId: String, granted: Boolean): Boolean {
        val file = consentFile(state)
        return try {
            FlockKit.withLock(state.resolve("locks"), "improvement-consent:$file") {
                val current = readConsentFile(file)
                val accounts = (current["accounts"] as? JsonObject ?: JsonObject(emptyMap())).toMutableMap()
                accounts[fingerprint(userId)] = buildJsonObject {
                    put("granted", granted)
                    put("at", System.currentTimeMillis())
                }
                atomicWrite(file, updatedConsent(current, accounts))
            }
            true
        } catch (e: Exception) {
            log.warn("Failed to write improvement consent", e)
            false
        }
    }

    private fun updatedConsent(current: JsonObject, accounts: Map<String, JsonElement>): JsonObject = buildJsonObject {
        put("schemaVersion", 1)
        put("accounts", JsonObject(accounts))
        current["legacyClaimed"]?.let { put("legacyClaimed", it) }
    }

    internal fun readConsent(state: Path, userId: String): String? {
        val file = consentFile(state)
        return try {
            FlockKit.withLock(state.resolve("locks"), "improvement-consent:$file") {
                val accounts = readConsentFile(file)["accounts"] as? JsonObject ?: return@withLock null
                val record = accounts[fingerprint(userId)] as? JsonObject ?: return@withLock null
                when (record["granted"]?.jsonPrimitive?.booleanOrNull) {
                    true -> "granted"
                    false -> "declined"
                    null -> null
                }
            }
        } catch (e: Exception) {
            log.warn("Failed to read improvement consent", e)
            null
        }
    }

    private fun readConsentAt(state: Path, userId: String): Long? {
        val file = consentFile(state)
        return try {
            FlockKit.withLock(state.resolve("locks"), "improvement-consent:$file") {
                val accounts = readConsentFile(file)["accounts"] as? JsonObject ?: return@withLock null
                val record = accounts[fingerprint(userId)] as? JsonObject ?: return@withLock null
                record["at"]?.jsonPrimitive?.longOrNull
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun readConsentFile(file: Path): JsonObject {
        if (!Files.isRegularFile(file)) return JsonObject(emptyMap())
        return try {
            val obj = Json.parseToJsonElement(Files.readString(file)) as? JsonObject ?: return JsonObject(emptyMap())
            if (obj["schemaVersion"]?.jsonPrimitive?.intOrNull != 1) JsonObject(emptyMap()) else obj
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
    }

    // ── durable signed-out pending choice ──────────────────────────────────────────

    private fun pendingFile(state: Path): Path = state.resolve("improvement-consent.pending.json")

    private fun readPending(state: Path): Pending? {
        val file = pendingFile(state)
        if (!Files.isRegularFile(file)) return null
        return try {
            val obj = Json.parseToJsonElement(Files.readString(file)) as? JsonObject ?: return null
            val granted = obj["granted"]?.jsonPrimitive?.booleanOrNull ?: return null
            val at = obj["at"]?.jsonPrimitive?.longOrNull ?: return null
            Pending(granted, at)
        } catch (e: Exception) {
            null
        }
    }

    private fun writePending(state: Path, granted: Boolean): Boolean = try {
        atomicWrite(
            pendingFile(state),
            buildJsonObject {
                put("granted", granted)
                put("at", System.currentTimeMillis())
            },
        )
        pendingMirror = granted
        true
    } catch (e: Exception) {
        log.warn("Failed to persist pending improvement choice", e)
        false
    }

    private fun clearPending(state: Path) {
        pendingMirror = null
        try {
            Files.deleteIfExists(pendingFile(state))
        } catch (e: Exception) {
            // A leftover pending is harmless: flush skips it once a newer consent record
            // exists (timestamp guard). Log so the failure is not silent.
            log.warn("Failed to clear pending improvement choice; flush will skip it if stale", e)
        }
    }

    private fun atomicWrite(file: Path, content: JsonObject) {
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, "improvement-consent", ".tmp")
        try {
            Files.writeString(tmp, content.toString(), StandardCharsets.UTF_8)
            // 0600 like the CLI; POSIX-only, a no-op on Windows where the ACL inherits.
            runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    // ── read-only LocalCrypto port (local-crypto.ts / host CliTokenBridge) ────────

    internal fun readUserId(configDir: Path): String? = try {
        val tokenEnc = configDir.resolve("token.enc")
        if (!Files.isRegularFile(tokenEnc)) {
            null
        } else {
            val blob = Json.parseToJsonElement(Files.readString(tokenEnc)) as? JsonObject
            val dek = loadDek(configDir)
            val jwt = if (blob == null || dek == null) {
                null
            } else {
                decryptGcm(dek, blob.str("ciphertext"), blob.str("iv"), blob.str("authTag"))
                    ?.toString(StandardCharsets.UTF_8)
            }
            jwt?.let { parseJwtUserId(it) }
        }
    } catch (e: Exception) {
        null
    }

    private fun loadDek(configDir: Path): ByteArray? {
        val dekFile = configDir.resolve("token.dek")
        if (!Files.isRegularFile(dekFile)) return null
        val wrapped = Json.parseToJsonElement(Files.readString(dekFile)) as? JsonObject ?: return null
        val kekId = wrapped.str("kekId") ?: return null
        val kekFile = configDir.resolve("keys").resolve("$kekId.bin")
        if (!Files.isRegularFile(kekFile)) return null
        val kek = Files.readAllBytes(kekFile)
        if (kek.size != 32) return null
        val dek = decryptGcm(kek, wrapped.str("encryptedDek"), wrapped.str("iv"), wrapped.str("authTag"))
        return dek?.takeIf { it.size == 32 }
    }

    private fun decryptGcm(key: ByteArray, ciphertextB64: String?, ivB64: String?, authTagB64: String?): ByteArray? {
        if (ciphertextB64 == null || ivB64 == null || authTagB64 == null) return null
        return try {
            val iv = Base64.getDecoder().decode(ivB64)
            val tag = Base64.getDecoder().decode(authTagB64)
            val ciphertext = Base64.getDecoder().decode(ciphertextB64)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            // JCE expects ciphertext || authTag concatenated (Node separates them).
            cipher.doFinal(ciphertext + tag)
        } catch (e: Exception) {
            null
        }
    }

    private fun parseJwtUserId(token: String): String? {
        val part = token.split(".").getOrNull(1) ?: return null
        return try {
            val payload = Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8))
            (payload as? JsonObject)?.str("userId")?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    internal fun resetForTest() {
        generation.set(0)
        cached = null
        pendingMirror = null
    }
}
