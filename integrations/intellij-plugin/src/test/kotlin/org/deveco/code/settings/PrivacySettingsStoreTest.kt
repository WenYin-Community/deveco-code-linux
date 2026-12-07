package org.deveco.code.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.deveco.code.util.devecoStorageRoot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Unit tests for [PrivacySettingsStore] (analytics switch only — the improvement
 * switch moved to [ImprovementConsentSync]): the merged write preserves unknown
 * keys and concurrent writers neither fail nor drop them.
 */
class PrivacySettingsStoreTest {

    private var originalKv: ByteArray? = null

    @Before
    fun prepareStore() {
        val kv = kvJsonPath()
        originalKv = if (Files.isRegularFile(kv)) Files.readAllBytes(kv) else null
        deleteKvPath()
        Files.createDirectories(kv.parent)
    }

    @After
    fun restoreStore() {
        deleteKvPath()
        originalKv?.let {
            Files.createDirectories(kvJsonPath().parent)
            Files.write(kvJsonPath(), it)
        }
    }

    @Test
    fun `a write preserves an unknown key written before it`() {
        seedKvJson("""{"language":"en","analytics_enabled":true}""")
        PrivacySettingsStore.writeAnalyticsEnabled(false)
        assertFalse(PrivacySettingsStore.readAnalyticsEnabled())
        assertEquals("en", readKey("language"))

        PrivacySettingsStore.writeAnalyticsEnabled(true)
        assertTrue(PrivacySettingsStore.readAnalyticsEnabled())
        assertEquals("en", readKey("language"))
    }

    @Test
    fun `concurrent writers never fail or drop the untouched key`() {
        seedKvJson("""{"language":"en"}""")
        val failures = ArrayList<Throwable>()
        val writers = (1..2).map { worker ->
            Thread {
                repeat(100) { round ->
                    try {
                        PrivacySettingsStore.writeAnalyticsEnabled((round + worker) % 2 == 0)
                    } catch (e: Throwable) {
                        synchronized(failures) { failures.add(e) }
                    }
                }
            }.apply { isDaemon = true }
        }
        writers.forEach { it.start() }
        writers.forEach { it.join() }

        assertTrue("concurrent writes failed: $failures", failures.isEmpty())
        assertEquals("en", readKey("language"))
    }

    @Test
    fun `missing store reads the product default`() {
        assertTrue(PrivacySettingsStore.readAnalyticsEnabled())
    }

    private fun readKey(key: String): String? {
        val file = kvJsonPath()
        if (!Files.isRegularFile(file)) return null
        val obj = Json.parseToJsonElement(Files.readString(file)) as? JsonObject ?: return null
        return obj[key]?.jsonPrimitive?.content
    }

    private fun seedKvJson(content: String) {
        val file = kvJsonPath()
        Files.createDirectories(file.parent)
        Files.writeString(file, content)
    }

    private fun kvJsonPath(): Path = devecoStorageRoot.resolve("state").resolve("kv.json")

    private fun deleteKvPath() {
        kvJsonPath().toFile().deleteRecursively()
    }
}
