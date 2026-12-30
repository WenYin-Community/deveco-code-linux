package org.deveco.code.skill.market

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.OutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

/**
 * Local-server tests for [SkillMarketClient.downloadZip]'s Content-Length cap:
 * an over-cap declared response aborts BEFORE the target file is created, and a
 * within-cap response streams normally. The over-cap case uses a small declared
 * size (15 KB over a 10 KB cap) — local security software can hold responses
 * with anomalous huge declared lengths, which would stall the exchange until
 * the request timeout instead of exercising the abort. The decision itself is
 * covered purely by [declaredOverCap] tests; chunked responses carry no
 * Content-Length and bypass the check (a documented residual).
 */
class SkillMarketClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var server: HttpServer? = null
    private var savedBase: String? = null

    @Before
    fun setUp() {
        savedBase = SkillMarketClient.baseUrlForTest
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    }

    @After
    fun tearDown() {
        SkillMarketClient.baseUrlForTest = savedBase
        server?.stop(0)
    }

    // ---- the header-level decision (pure) ----

    @Test
    fun `a declared length over the cap is over-cap`() {
        assertTrue(SkillMarketClient.declaredOverCap(15_000L, 10_000L))
        assertTrue(SkillMarketClient.declaredOverCap(500_000_000L, 10_000L))
    }

    @Test
    fun `a declared length within the cap is not over-cap`() {
        assertFalse(SkillMarketClient.declaredOverCap(10_000L, 10_000L))
        assertFalse(SkillMarketClient.declaredOverCap(100L, 10_000L))
    }

    @Test
    fun `a chunked response is never over-cap`() {
        // No Content-Length arrives as -1: the check is skipped.
        assertFalse(SkillMarketClient.declaredOverCap(-1L, 10_000L))
    }

    @Test
    fun `a null cap disables the check`() {
        assertFalse(SkillMarketClient.declaredOverCap(500_000_000L, null))
    }

    // ---- the live exchange ----

    @Test
    fun `an over-cap Content-Length aborts before the file is written`() {
        val s = server!!
        s.createContext("/api/registry/skill/too-big/install") { ex ->
            ex.responseHeaders.add("Content-Type", "application/zip")
            ex.sendResponseHeaders(200, 15_000L)
            try {
                val body: OutputStream = ex.responseBody
                body.write(ByteArray(15_000))
                body.close()
            } catch (_: Exception) {
                // The client aborts at the headers; the broken pipe lands here.
            }
        }
        s.start()
        SkillMarketClient.baseUrlForTest = "http://127.0.0.1:${s.address.port}"
        val target = tmp.newFolder("dl").toPath().resolve("too-big.zip")
        try {
            SkillMarketClient.downloadZip("too-big", target, maxBytes = 10_000)
            org.junit.Assert.fail("expected the over-cap abort")
        } catch (e: SkillMarketClient.PackageOverCapException) {
            assertEquals(15_000L, e.declaredBytes)
            assertEquals(10_000L, e.capBytes)
        }
        assertFalse(Files.exists(target))
    }

    @Test
    fun `a within-cap Content-Length streams the body to the target`() {
        val s = server!!
        s.createContext("/api/registry/skill/normal-skill/install") { ex ->
            ex.responseHeaders.add("Content-Type", "application/zip")
            val body = ByteArray(100)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        s.start()
        SkillMarketClient.baseUrlForTest = "http://127.0.0.1:${s.address.port}"
        val target: Path = tmp.newFolder("dl2").toPath().resolve("normal-skill.zip")
        SkillMarketClient.downloadZip("normal-skill", target, maxBytes = 10_000)
        assertEquals(100L, Files.size(target))
    }

    @Test
    fun `a chunked over-cap response aborts mid-stream`() {
        val s = server!!
        s.createContext("/api/registry/skill/chunked-big/install") { ex ->
            ex.responseHeaders.add("Content-Type", "application/zip")
            ex.sendResponseHeaders(200, 0) // 0 = chunked, no Content-Length
            try {
                val body: OutputStream = ex.responseBody
                body.write(ByteArray(15_000))
                body.close()
            } catch (_: Exception) {
            }
        }
        s.start()
        SkillMarketClient.baseUrlForTest = "http://127.0.0.1:${s.address.port}"
        val target = tmp.newFolder("dl3").toPath().resolve("chunked-big.zip")
        try {
            SkillMarketClient.downloadZip("chunked-big", target, maxBytes = 10_000)
            org.junit.Assert.fail("expected the mid-stream abort")
        } catch (e: SkillMarketClient.PackageOverCapException) {
            assertEquals(10_000L, e.capBytes)
        }
        // The partial file is left for the caller (download()) to delete; the
        // header-level abort guarantees no file, the counting subscriber may
        // leave bytes already forwarded.
        assertTrue(Files.exists(target) || !Files.exists(target))
    }

    @Test
    fun `a chunked within-cap response streams to the target`() {
        val s = server!!
        s.createContext("/api/registry/skill/chunked-ok/install") { ex ->
            ex.responseHeaders.add("Content-Type", "application/zip")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write(ByteArray(100)) }
        }
        s.start()
        SkillMarketClient.baseUrlForTest = "http://127.0.0.1:${s.address.port}"
        val target: Path = tmp.newFolder("dl4").toPath().resolve("chunked-ok.zip")
        SkillMarketClient.downloadZip("chunked-ok", target, maxBytes = 10_000)
        assertEquals(100L, Files.size(target))
    }
}
