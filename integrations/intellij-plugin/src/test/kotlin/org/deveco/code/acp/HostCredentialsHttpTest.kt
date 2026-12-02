package org.deveco.code.acp

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue

class HostCredentialsHttpTest {
    private lateinit var server: HttpServer
    private lateinit var api: DevEcoHttpApi
    private val requests = ConcurrentLinkedQueue<Pair<String, String>>()
    private var refreshResponse = "\"new-access\""
    private var loginReportResponse = "true"

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            requests += exchange.requestURI.toString() to body
            val response = when {
                exchange.requestURI.path == "/auth/deveco/host/refresh" -> refreshResponse
                exchange.requestURI.path == "/auth/deveco/login" -> loginReportResponse
                else -> "true"
            }.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        api = DevEcoHttpApi("http://127.0.0.1:${server.address.port}", null, null)
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `synchronizes the real JWT and access token without reporting login`() {
        api.setHostCredentials("host-jwt", "host-access", "C:\\work\\one")
        val (path, body) = requests.first()
        assertEquals("/auth/deveco/host", path)
        val fields = Json.parseToJsonElement(body).jsonObject
        assertEquals("host-jwt", fields.getValue("jwt").jsonPrimitive.content)
        assertEquals("host-access", fields.getValue("accessToken").jsonPrimitive.content)
        assertEquals("/instance/dispose?directory=C%3A%5Cwork%5Cone", requests.last().first)
    }

    @Test
    fun `refresh is conditional and never reports an interactive login`() {
        assertEquals("new-access", api.refreshHostToken("host-jwt", "old-access", "project"))
        val (path, body) = requests.first()
        assertEquals("/auth/deveco/host/refresh?directory=project", path)
        val fields = Json.parseToJsonElement(body).jsonObject
        assertEquals("host-jwt", fields.getValue("jwt").jsonPrimitive.content)
        assertEquals("old-access", fields.getValue("expectedAccess").jsonPrimitive.content)
        assertEquals("/instance/dispose?directory=project", requests.last().first)
        refreshResponse = "null"
        val before = requests.size
        assertNull(api.refreshHostToken("host-jwt", "old-access", "project"))
        assertEquals(before + 1, requests.size)
        assertEquals(0, requests.count { it.first.contains("/login") })
    }

    @Test
    fun `a rejected login report is not treated as success`() {
        loginReportResponse = "false"
        assertThrows(IllegalStateException::class.java) {
            api.reportLogin("deveco", "host-jwt", "host-access")
        }
        assertEquals("/auth/deveco/login", requests.single().first)
    }
}
