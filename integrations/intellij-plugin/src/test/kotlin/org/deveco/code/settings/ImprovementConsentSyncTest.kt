package org.deveco.code.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Unit tests for [ImprovementConsentSync] against temporary storage roots: the
 * read-only LocalCrypto port, the consent store under the CLI-compatible Flock lock,
 * and the review-driven guarantees — latest-wins ordering, claim never overriding an
 * explicit choice, durable signed-out pending across restart, and visible write failure.
 * Encryption fixtures use real javax.crypto (no mocks), mirroring `security/local-crypto.ts`.
 */
class ImprovementConsentSyncTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: Path

    @Before
    fun setUp() {
        ImprovementConsentSync.resetForTest()
        root = tmp.newFolder("storage").toPath()
    }

    @After
    fun tearDown() {
        ImprovementConsentSync.resetForTest()
    }

    // ── LocalCrypto reader ───────────────────────────────────────────────────────

    @Test
    fun readUserIdDecryptsTokenEnc() {
        seedAccount("user-1")
        assertEquals("user-1", ImprovementConsentSync.readUserId(root.resolve("config")))
    }

    @Test
    fun readUserIdNullWithoutToken() {
        assertNull(ImprovementConsentSync.readUserId(root.resolve("config")))
    }

    @Test
    fun readUserIdNullOnCorruptKek() {
        seedAccount("user-1")
        Files.write(root.resolve("config/keys/kek-v1.bin"), ByteArray(8))
        assertNull(ImprovementConsentSync.readUserId(root.resolve("config")))
    }

    // ── consent file store ───────────────────────────────────────────────────────

    @Test
    fun writeThenReadConsentRoundTrips() {
        val state = root.resolve("state")
        assertTrue(ImprovementConsentSync.writeConsent(state, "user-1", true))
        assertEquals("granted", ImprovementConsentSync.readConsent(state, "user-1"))
        assertTrue(ImprovementConsentSync.writeConsent(state, "user-1", false))
        assertEquals("declined", ImprovementConsentSync.readConsent(state, "user-1"))

        val file = Json.parseToJsonElement(Files.readString(state.resolve("improvement-consent.json"))).jsonObject
        assertEquals(1, file["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertTrue(file["accounts"]!!.jsonObject.containsKey(sha256Hex("user-1").substring(0, 16)))
    }

    @Test
    fun readConsentNullForUnknownAccount() {
        val state = root.resolve("state")
        ImprovementConsentSync.writeConsent(state, "user-1", true)
        assertNull(ImprovementConsentSync.readConsent(state, "user-2"))
    }

    @Test
    fun writePreservesLegacyClaimAndOtherAccounts() {
        val state = root.resolve("state")
        Files.createDirectories(state)
        val existing = buildJsonObject {
            put("schemaVersion", 1)
            put("legacyClaimed", true)
            put(
                "accounts",
                buildJsonObject {
                    put(
                        sha256Hex("other").substring(0, 16),
                        buildJsonObject {
                            put("granted", true)
                            put("at", 1L)
                        },
                    )
                },
            )
        }
        Files.writeString(state.resolve("improvement-consent.json"), existing.toString())

        ImprovementConsentSync.writeConsent(state, "user-1", false)
        val file = Json.parseToJsonElement(Files.readString(state.resolve("improvement-consent.json"))).jsonObject
        assertEquals(true, file["legacyClaimed"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(2, file["accounts"]!!.jsonObject.size)
        assertEquals("granted", ImprovementConsentSync.readConsent(state, "other"))
        assertEquals("declined", ImprovementConsentSync.readConsent(state, "user-1"))
    }

    // ── force write (settings) ───────────────────────────────────────────────────

    @Test
    fun pushSignedInWritesAccountRecord() {
        seedAccount("user-1")
        assertEquals(ImprovementConsentSync.PushResult.WRITTEN, ImprovementConsentSync.pushSync(true, root))
        assertEquals("granted", ImprovementConsentSync.readConsent(root.resolve("state"), "user-1"))
        assertEquals("granted", ImprovementConsentSync.cachedState()?.consent)
    }

    @Test
    fun rapidTogglesLastWins() {
        seedAccount("user-1")
        val latch = CountDownLatch(4)
        // Submitted in user-action order; the single-thread writer must land them FIFO.
        ImprovementConsentSync.submitPush(true, root) { _, _ -> latch.countDown() }
        ImprovementConsentSync.submitPush(false, root) { _, _ -> latch.countDown() }
        ImprovementConsentSync.submitPush(true, root) { _, _ -> latch.countDown() }
        ImprovementConsentSync.submitPush(false, root) { _, _ -> latch.countDown() }
        assertTrue("writes did not complete", latch.await(10, TimeUnit.SECONDS))
        assertEquals("declined", ImprovementConsentSync.readConsent(root.resolve("state"), "user-1"))
    }

    @Test
    fun generationAdvancesOnEachWrite() {
        seedAccount("user-1")
        val before = ImprovementConsentSync.currentGeneration()
        ImprovementConsentSync.pushSync(true, root)
        val after = ImprovementConsentSync.currentGeneration()
        assertTrue(after > before)
        // A callback captured before a newer write must see itself as stale.
        assertTrue(before != ImprovementConsentSync.currentGeneration())
    }

    @Test
    fun signedOutPendingWriteFailureReturnsFailed() {
        // A non-empty directory at the pending path makes the pending write fail.
        val pending = root.resolve("state/improvement-consent.pending.json")
        Files.createDirectories(pending)
        Files.writeString(pending.resolve("sentinel"), "keep")
        assertEquals(ImprovementConsentSync.PushResult.FAILED, ImprovementConsentSync.pushSync(true, root))
    }

    @Test
    fun flushSkipsStalePendingOverNewerConsent() {
        seedAccount("user-1")
        val state = root.resolve("state")
        Files.createDirectories(state)
        // A leftover pending older than the current explicit consent record.
        Files.writeString(
            state.resolve("improvement-consent.pending.json"),
            buildJsonObject {
                put("granted", true)
                put("at", 1000L)
            }.toString(),
        )
        ImprovementConsentSync.writeConsent(state, "user-1", false)

        ImprovementConsentSync.flushSync(root)

        assertEquals("declined", ImprovementConsentSync.readConsent(state, "user-1"))
        assertFalse(ImprovementConsentSync.hasPending(root))
    }

    @Test
    fun pushWriteFailureIsReported() {
        seedAccount("user-1")
        // A non-empty directory at the consent file path makes the atomic move fail.
        val file = root.resolve("state/improvement-consent.json")
        Files.createDirectories(file)
        Files.writeString(file.resolve("sentinel"), "keep")
        assertEquals(ImprovementConsentSync.PushResult.FAILED, ImprovementConsentSync.pushSync(true, root))
    }

    // ── durable signed-out pending ───────────────────────────────────────────────

    @Test
    fun pushSignedOutPersistsPending() {
        assertEquals(ImprovementConsentSync.PushResult.SIGNED_OUT, ImprovementConsentSync.pushSync(true, root))
        assertTrue(ImprovementConsentSync.hasPending(root))
        assertEquals(true, ImprovementConsentSync.pendingChoice())
        assertFalse(Files.exists(root.resolve("state/improvement-consent.json")))
    }

    @Test
    fun pendingSurvivesRestartAndFlushesAfterSignIn() {
        ImprovementConsentSync.pushSync(false, root)
        // Simulate a new process: in-memory mirrors cleared, only the file survives.
        ImprovementConsentSync.resetForTest()
        assertNull(ImprovementConsentSync.pendingChoice())

        seedAccount("user-1")
        ImprovementConsentSync.flushSync(root)
        assertEquals("declined", ImprovementConsentSync.readConsent(root.resolve("state"), "user-1"))
        assertFalse(ImprovementConsentSync.hasPending(root))
    }

    // ── migration force-overwrites (login checkbox is an explicit choice) ──────────

    @Test
    fun migratedLoginChoiceForceOverwritesExistingRecord() {
        seedAccount("user-1")
        ImprovementConsentSync.writeConsent(root.resolve("state"), "user-1", false)
        val latch = CountDownLatch(1)
        var result: ImprovementConsentSync.PushResult? = null
        ImprovementConsentSync.pushMigrated(true, root) {
            result = it
            latch.countDown()
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        assertEquals(ImprovementConsentSync.PushResult.WRITTEN, result)
        assertEquals("granted", ImprovementConsentSync.readConsent(root.resolve("state"), "user-1"))
    }

    @Test
    fun migratedSignedOutPersistsPending() {
        val latch = CountDownLatch(1)
        ImprovementConsentSync.pushMigrated(true, root) { latch.countDown() }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        assertTrue(ImprovementConsentSync.hasPending(root))
        assertEquals(true, ImprovementConsentSync.pendingChoice())
    }

    // ── refresh ──────────────────────────────────────────────────────────────────

    @Test
    fun refreshReportsSignedOutThenSignedIn() {
        assertFalse(ImprovementConsentSync.refresh(root)!!.loggedIn)
        seedAccount("user-1")
        ImprovementConsentSync.writeConsent(root.resolve("state"), "user-1", true)
        val state = ImprovementConsentSync.refresh(root)!!
        assertTrue(state.loggedIn)
        assertEquals("granted", state.consent)
    }

    @Test
    fun refreshUndecidedIsLoggedInWithNullConsent() {
        seedAccount("user-1")
        val state = ImprovementConsentSync.refresh(root)!!
        assertTrue(state.loggedIn)
        assertNull(state.consent)
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────

    private fun seedAccount(userId: String) {
        val config = root.resolve("config")
        val keys = config.resolve("keys")
        Files.createDirectories(keys)
        val kek = randomBytes(32)
        Files.write(keys.resolve("kek-v1.bin"), kek)
        val dek = randomBytes(32)
        val wrapped = encryptGcm(kek, dek)
        Files.writeString(
            config.resolve("token.dek"),
            buildJsonObject {
                put("version", 1)
                put("algorithm", "aes-256-gcm")
                put("kekId", "kek-v1")
                put("encryptedDek", wrapped.first)
                put("iv", wrapped.second)
                put("authTag", wrapped.third)
                put("timeStamp", System.currentTimeMillis())
            }.toString(),
        )
        val jwt = "header." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"userId":"$userId"}""".toByteArray(StandardCharsets.UTF_8)) + ".signature"
        val blob = encryptGcm(dek, jwt.toByteArray(StandardCharsets.UTF_8))
        Files.writeString(
            config.resolve("token.enc"),
            buildJsonObject {
                put("version", 1)
                put("algorithm", "aes-256-gcm")
                put("ciphertext", blob.first)
                put("iv", blob.second)
                put("authTag", blob.third)
                put("timeStamp", System.currentTimeMillis())
            }.toString(),
        )
    }

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

    private fun encryptGcm(key: ByteArray, plaintext: ByteArray): Triple<String, String, String> {
        val iv = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val output = cipher.doFinal(plaintext)
        val ciphertext = output.copyOfRange(0, output.size - 16)
        val tag = output.copyOfRange(output.size - 16, output.size)
        val encoder = Base64.getEncoder()
        return Triple(encoder.encodeToString(ciphertext), encoder.encodeToString(iv), encoder.encodeToString(tag))
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
