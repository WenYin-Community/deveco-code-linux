package org.deveco.code.settings

import com.intellij.ide.util.PropertiesComponent
import com.intellij.testFramework.LightPlatformTestCase
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Platform tests for [ToolImprovementConsentMigrator]: the legacy IDE login-checkbox
 * property is force-written into the account-scoped consent file (no kv.json) and the
 * property is always retired, so it can never survive a restart and reverse a newer
 * settings choice — including a deferred-migration → login → settings-change → restart
 * sequence.
 */
class ToolImprovementConsentMigratorTest : LightPlatformTestCase() {

    private val consentKey = "deveco.code.data.toolImprovement.enabled"
    private lateinit var root: Path

    override fun setUp() {
        super.setUp()
        ImprovementConsentSync.resetForTest()
        root = Files.createTempDirectory("consent-migrator")
        PropertiesComponent.getInstance().unsetValue(consentKey)
    }

    override fun tearDown() {
        PropertiesComponent.getInstance().unsetValue(consentKey)
        ImprovementConsentSync.resetForTest()
        root.toFile().deleteRecursively()
        super.tearDown()
    }

    fun testWithoutLegacyKeyNothingIsWritten() {
        ToolImprovementConsentMigrator.migrate(root)
        assertFalse(Files.exists(consentFile()))
        assertNull(PropertiesComponent.getInstance().getValue(consentKey))
    }

    fun testLegacyTrueMigratesToGrantedAndClearsTheKey() {
        seedAccount("user-1")
        PropertiesComponent.getInstance().setValue(consentKey, "true")

        ToolImprovementConsentMigrator.migrate(root)

        assertEquals("granted", ImprovementConsentSync.readConsent(state(), "user-1"))
        assertNull(PropertiesComponent.getInstance().getValue(consentKey))
    }

    fun testLegacyFalseMigratesToDeclined() {
        seedAccount("user-1")
        PropertiesComponent.getInstance().setValue(consentKey, "false")

        ToolImprovementConsentMigrator.migrate(root)

        assertEquals("declined", ImprovementConsentSync.readConsent(state(), "user-1"))
        assertNull(PropertiesComponent.getInstance().getValue(consentKey))
    }

    fun testLoginCheckboxForceOverwritesExistingRecord() {
        seedAccount("user-1")
        ImprovementConsentSync.writeConsent(state(), "user-1", false)
        PropertiesComponent.getInstance().setValue(consentKey, "true")

        ToolImprovementConsentMigrator.migrate(root)

        assertEquals("granted", ImprovementConsentSync.readConsent(state(), "user-1"))
        assertNull(PropertiesComponent.getInstance().getValue(consentKey))
    }

    fun testSignedOutPersistsPendingAndClearsTheProperty() {
        PropertiesComponent.getInstance().setValue(consentKey, "true")

        ToolImprovementConsentMigrator.migrate(root)

        assertNull(PropertiesComponent.getInstance().getValue(consentKey))
        assertFalse(Files.exists(consentFile()))
        assertTrue(ImprovementConsentSync.hasPending(root))
        assertEquals(true, ImprovementConsentSync.pendingChoice())
    }

    fun testFailedConsentWriteKeepsTheProperty() {
        seedAccount("user-1")
        // A non-empty directory at the consent path makes the force write fail.
        Files.createDirectories(consentFile())
        Files.writeString(consentFile().resolve("sentinel"), "keep")
        PropertiesComponent.getInstance().setValue(consentKey, "true")

        ToolImprovementConsentMigrator.migrate(root)

        assertEquals("true", PropertiesComponent.getInstance().getValue(consentKey))
    }

    fun testFailedPendingWriteKeepsTheProperty() {
        // Signed out and the pending path is unwritable: nothing durable, keep the property.
        val pending = state().resolve("improvement-consent.pending.json")
        Files.createDirectories(pending)
        Files.writeString(pending.resolve("sentinel"), "keep")
        PropertiesComponent.getInstance().setValue(consentKey, "true")

        ToolImprovementConsentMigrator.migrate(root)

        assertEquals("true", PropertiesComponent.getInstance().getValue(consentKey))
    }

    fun testDeferredLoginChangeRestartIsNotReversed() {
        // 1. Signed out at startup: the choice is persisted as pending and the property retired.
        PropertiesComponent.getInstance().setValue(consentKey, "true")
        ToolImprovementConsentMigrator.migrate(root)
        assertNull(PropertiesComponent.getInstance().getValue(consentKey))

        // 2. Login: the pending choice flushes to the account record.
        seedAccount("user-1")
        ImprovementConsentSync.flushSync(root)
        assertEquals("granted", ImprovementConsentSync.readConsent(state(), "user-1"))

        // 3. User explicitly turns it off in settings.
        ImprovementConsentSync.pushSync(false, root)
        assertEquals("declined", ImprovementConsentSync.readConsent(state(), "user-1"))

        // 4. Restart (mirrors cleared): the property is gone, so nothing reverses the decline.
        ImprovementConsentSync.resetForTest()
        ToolImprovementConsentMigrator.migrate(root)
        assertEquals("declined", ImprovementConsentSync.readConsent(state(), "user-1"))
    }

    fun testMigrationIsOneShot() {
        seedAccount("user-1")
        PropertiesComponent.getInstance().setValue(consentKey, "true")
        ToolImprovementConsentMigrator.migrate(root)
        assertEquals("granted", ImprovementConsentSync.readConsent(state(), "user-1"))

        ImprovementConsentSync.writeConsent(state(), "user-1", false)
        ToolImprovementConsentMigrator.migrate(root)
        assertEquals("declined", ImprovementConsentSync.readConsent(state(), "user-1"))
    }

    private fun state(): Path = root.resolve("state")

    private fun consentFile(): Path = state().resolve("improvement-consent.json")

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
}
