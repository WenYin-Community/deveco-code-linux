package org.deveco.code.acp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ledger.FileCaptureProtocol
import org.deveco.code.session.ledger.FileChangeLedger
import org.deveco.code.session.ledger.FileLedgerLimits
import org.deveco.code.session.ledger.HttpFileCaptureSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Unit tests for [DevEcoHttpApi] against a loopback stub server (JDK
 * HttpServer): Basic-Auth injection on every route, `?directory=` query
 * propagation, request routing and payloads, JSON response parsing, and
 * non-2xx error mapping.
 */
class DevEcoHttpApiTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: StubServer
    private lateinit var api: DevEcoHttpApi

    @Before
    fun setUp() {
        server = StubServer()
        api = DevEcoHttpApi(server.baseUrl, "deveco_user", "secret-pass")
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun sendsBasicAuthHeaderOnEveryRequest() {
        server.stub("/mcp")
        api.mcpServers("/dir")

        val request = server.recordedRequests.single()
        val expected = "Basic " + Base64.getEncoder()
            .encodeToString("deveco_user:secret-pass".toByteArray(StandardCharsets.UTF_8))
        assertEquals(expected, request.header("Authorization"))
    }

    @Test
    fun omitsAuthorizationHeaderWithoutPassword() {
        val unauthenticated = DevEcoHttpApi(server.baseUrl, "deveco_user", null)
        server.stub("/mcp")
        unauthenticated.mcpServers("/dir")

        assertNull(server.recordedRequests.single().header("Authorization"))
    }

    @Test
    fun sendsIdeLanguageHeaderOnEveryRequest() {
        server.stub("/mcp")
        api.mcpServers("/dir")

        // The IDE locale is fixed for the process, so the header equals the
        // bundle's own language rather than the JVM default locale, and it is
        // always one of the two gateway contract values.
        assertEquals(MyMessageBundle.cloudLanguage(), server.recordedRequests.single().header("x-opencode-language"))
        assertTrue(server.recordedRequests.single().header("x-opencode-language") in setOf("cn", "en"))
    }

    @Test
    fun cloudLanguageMapsChineseVariantsToCnAndEverythingElseToEn() {
        assertEquals("cn", MyMessageBundle.cloudLanguage("zh"))
        assertEquals("cn", MyMessageBundle.cloudLanguage("zh-CN"))
        assertEquals("cn", MyMessageBundle.cloudLanguage("zh-Hans-CN"))
        assertEquals("cn", MyMessageBundle.cloudLanguage("cn"))
        assertEquals("en", MyMessageBundle.cloudLanguage("en"))
        assertEquals("en", MyMessageBundle.cloudLanguage("en-US"))
        assertEquals("en", MyMessageBundle.cloudLanguage("ja"))
        assertEquals("en", MyMessageBundle.cloudLanguage(""))
    }

    @Test
    fun archiveAndUnarchiveSessionPatchSessionWithDirectory() {
        api.archiveSession("s-1", "/work/dir", 42L)
        var request = server.recordedRequests.single()
        assertEquals("PATCH", request.method)
        assertEquals("/session/s-1", request.path)
        assertEquals("directory=%2Fwork%2Fdir", request.query)
        assertTrue(request.body.contains("\"archived\":42"))

        api.unarchiveSession("s-1", "/work/dir")
        request = server.recordedRequests[1]
        assertEquals("PATCH", request.method)
        assertTrue(request.body.contains("\"archived\":null"))
    }

    @Test
    fun deleteSessionMapsBackendConfirmation() {
        server.stub("/session", body = "true")
        assertTrue(api.deleteSession("s-1", "/dir"))

        server.stub("/session", body = "false")
        assertFalse(api.deleteSession("s-1", "/dir"))

        assertEquals("DELETE", server.recordedRequests.last().method)
    }

    @Test
    fun deleteSessionMapsHttpError() {
        server.stub("/session", status = 500, body = "boom")
        val error = assertThrows(IOException::class.java) {
            api.deleteSession("s-1", "/dir")
        }
        assertTrue(error.message!!.contains("HTTP 500"))
    }

    @Test
    fun sessionMessagesReadOnlyNumericErrorStatusCodes() {
        server.stub(
            "/session",
            body = """
                [{"info":{"id":"a-1","role":"assistant","time":{"created":1,"completed":2},
                "error":{"name":"APIError","data":{"message":"gateway rejected","statusCode":502}}}},
                {"info":{"id":"a-2","role":"assistant","time":{"created":1,"completed":2},
                "error":{"name":"APIError","data":{"message":"gateway rejected","statusCode":"502"}}}},
                {"info":{"id":"a-3","role":"assistant","time":{"created":1,"completed":2},
                "error":{"name":"APIError","data":{"message":"gateway rejected"}}}}]
            """.trimIndent(),
        )

        val messages = api.sessionMessages("s-1", "/dir").associateBy { it.id }

        assertEquals(502, messages.getValue("a-1").errorStatusCode)
        assertNull(messages.getValue("a-2").errorStatusCode)
        assertNull(messages.getValue("a-3").errorStatusCode)
    }

    @Test
    fun sessionMessagesSendsBoundedPageLimit() {
        server.stub("/session", body = "[]")

        api.sessionMessages("s-1", "/dir", limit = 20)

        assertEquals("directory=%2Fdir&limit=20", server.recordedRequests.single().query)
    }

    @Test
    fun sessionDiffParsesPatchTexts() {
        server.stub(
            "/session",
            body = """
                [{"file":"a.kt","additions":2,"deletions":1,
                "fullContext":true,"patch":"@@ -1,2 +1,3 @@\n line0\n-old\n+new\n+extra\n"}]
            """.trimIndent(),
        )
        val diff = api.sessionDiff("s-1", "/dir").single()
        assertEquals("a.kt", diff.path)
        assertEquals(2, diff.additions)
        assertEquals(1, diff.deletions)
        assertEquals("line0\nold\n", diff.beforeText)
        assertEquals("line0\nnew\nextra\n", diff.afterText)
        assertTrue(diff.fullContext)
    }

    @Test
    fun sessionDiffPreservesCrLfContentAndNoNewlineMarker() {
        server.stub(
            "/session",
            body = """
                [{"file":"q.txt","additions":3,"deletions":1,"status":"modified","fullContext":true,
                "patch":"@@ -1,1 +1,3 @@\n-22\n\\ No newline at end of file\n+22\n+line1\n+line2\r\n"}]
            """.trimIndent(),
        )
        val diff = api.sessionDiff("s-1", "/dir").single()
        assertEquals("22", diff.beforeText)
        assertEquals("22\nline1\nline2\r\n", diff.afterText)
        assertTrue(diff.fullContext)
    }

    @Test
    fun sessionDiffReturnsEmptyForNonArrayPayload() {
        server.stub("/session", body = "{}")
        assertTrue(api.sessionDiff("s-1", "/dir").isEmpty())
    }

    @Test
    fun activeSessionIdsSkipsArchivedSessions() {
        server.stub("/session", body = """[{"id":"live"},{"id":"gone","time":{"archived":123}}]""")
        assertEquals(setOf("live"), api.activeSessionIds("/dir"))

        val query = server.recordedRequests.single().query!!
        assertTrue(query.contains("roots=true"))
        assertTrue(query.contains("limit=1000"))
    }

    @Test
    fun mcpServersParseStatusAndError() {
        server.stub("/mcp", body = """{"mcp-a":{"status":"connected"},"mcp-b":{"status":"error","error":"boom"}}""")
        val servers = api.mcpServers("/dir")
        assertEquals(2, servers.size)
        assertEquals(DevEcoHttpApi.McpServerStatus("mcp-a", "connected", null), servers[0])
        assertEquals(DevEcoHttpApi.McpServerStatus("mcp-b", "error", "boom"), servers[1])
    }

    @Test
    fun pathsParsesCodePathsAndThrowsOnInvalidPayload() {
        server.stub("/path", body = "[]")
        val error = assertThrows(IOException::class.java) {
            api.paths("/dir")
        }
        assertTrue(error.message!!.contains("workspace paths"))

        server.stub(
            "/path",
            body = """{"home":"/h","config":"/c","projectConfig":"/pc","worktree":"/wt"}""",
        )
        val paths = api.paths("/dir")
        assertEquals("/h", paths.home)
        assertEquals("/c", paths.config)
        assertEquals("/pc", paths.projectConfig)
        assertEquals("/wt", paths.worktree)
        assertEquals("/dir", paths.directory)
    }

    @Test
    fun skillsInferScopeFromLocation() {
        val config = tmp.newFolder("config")
        val project = tmp.newFolder("project")
        server.stub(
            "/path",
            body = buildJsonObject {
                put("config", config.absolutePath)
                put("projectConfig", File(project, ".deveco/deveco.jsonc").absolutePath)
                put("worktree", project.absolutePath)
            }.toString(),
        )
        server.stub(
            "/skill/status",
            body = buildJsonArray {
                add(
                    buildJsonObject {
                        put("name", "alpha")
                        put("description", "Project skill")
                        put("location", File(project, ".deveco/skills/alpha").absolutePath)
                    },
                )
                add(
                    buildJsonObject {
                        put("name", "zeta")
                        put("location", File(config, "skills/zeta").absolutePath)
                    },
                )
                add(
                    buildJsonObject {
                        put("name", "builtin-one")
                        put("location", File(tmp.root, "b").absolutePath)
                        put("scope", "builtin")
                        put("enabled", false)
                    },
                )
            }.toString(),
        )

        val skills = api.skills("/elsewhere")
        assertEquals(listOf("alpha", "builtin-one", "zeta"), skills.map { it.name })
        assertEquals(DevEcoHttpApi.SkillScope.PROJECT, skills[0].scope)
        assertEquals("Project skill", skills[0].description)
        assertTrue(skills[0].enabled)
        assertEquals(DevEcoHttpApi.SkillScope.BUILTIN, skills[1].scope)
        assertFalse(skills[1].enabled)
        assertEquals(DevEcoHttpApi.SkillScope.GLOBAL, skills[2].scope)
    }

    @Test
    fun setSkillEnabledPatchesScopeAndEnabled() {
        api.setSkillEnabled("my skill", DevEcoHttpApi.SkillScope.GLOBAL, false, "/dir")

        val request = server.recordedRequests.single()
        assertEquals("PATCH", request.method)
        assertEquals("/skill/my%20skill", request.path)
        assertTrue(request.body.contains("\"scope\":\"global\""))
        assertTrue(request.body.contains("\"enabled\":false"))
    }

    @Test
    fun modelsKeepConnectedProvidersOnlyAndRankBuiltinFirst() {
        server.stub(
            "/provider",
            body = """
                {
                  "all": [
                    {"id": "acme", "name": "Acme", "key": "sk-1", "models": {"m1": {"id": "m1", "name": "Model One"}}},
                    {"id": "deveco", "name": "DevEco Code", "models": {"glm": {"id": "glm", "name": "GLM"}}},
                    {"id": "nokey", "name": "NoKey", "models": {"m2": {"id": "m2", "name": "M Two"}}}
                  ],
                  "connected": ["acme", "deveco", "nokey"]
                }
            """.trimIndent(),
        )
        val models = api.models("/dir")
        assertEquals(listOf("deveco", "acme"), models.map { it.providerId })
        assertEquals(listOf("glm", "m1"), models.map { it.modelId })
        assertEquals("GLM", models[0].modelName)
    }

    @Test
    fun modelsParseLimitsPricingCapabilitiesAndModalities() {
        server.stub(
            "/provider",
            body = """
                {
                  "all": [
                    {
                      "id": "acme",
                      "name": "Acme",
                      "key": "sk-1",
                      "models": {
                        "m1": {
                          "id": "m1",
                          "name": "Model One",
                          "limit": {"context": 128000, "input": 96000, "output": 8192},
                          "cost": {"input": 0.5, "output": 1.25, "cache": {"read": 0.1, "write": 0.2}},
                          "capabilities": {
                            "reasoning": true,
                            "toolcall": true,
                            "attachment": false,
                            "input": {"text": true, "image": true},
                            "output": {"text": true}
                          },
                          "release_date": "2026-01-02"
                        }
                      }
                    }
                  ],
                  "connected": ["acme"]
                }
            """.trimIndent(),
        )
        val details = api.models("/dir").single().details ?: error("expected model details")

        assertEquals(128000L, details.contextLimit)
        assertEquals(96000L, details.inputLimit)
        assertEquals(8192L, details.outputLimit)
        assertEquals(0.5, details.inputCost!!, 0.0)
        assertEquals(1.25, details.outputCost!!, 0.0)
        assertEquals(0.1, details.cacheReadCost!!, 0.0)
        assertEquals(0.2, details.cacheWriteCost!!, 0.0)
        assertEquals("2026-01-02", details.releaseDate)
        assertTrue(details.reasoning)
        assertTrue(details.toolCall)
        assertFalse(details.attachment)
        assertEquals(listOf("text", "image"), details.inputModalities)
        assertEquals(listOf("text"), details.outputModalities)
    }

    @Test
    fun modelsEmptyWithoutConnectedProviders() {
        server.stub("/provider", body = """{"all":[{"id":"acme","models":{"m1":{"id":"m1"}}}],"connected":[]}""")
        assertTrue(api.models("/dir").isEmpty())
    }

    @Test
    fun mcpConfigPatchPersistsWithoutRuntimeRegistration() {
        api.addMcpConfigPatch(
            buildJsonObject {
                put(
                    "mcp",
                    buildJsonObject {
                        put("srv", buildJsonObject { put("type", "remote") })
                    },
                )
            },
            "/dir",
        )

        val request = server.recordedRequests.single()
        assertEquals("PATCH", request.method)
        assertEquals("/config", request.path)
        assertEquals("directory=%2Fdir", request.query)
    }

    @Test
    fun updateGlobalConfigPatchesGlobalEndpoint() {
        api.updateGlobalConfig(buildJsonObject { put("disabled_providers", buildJsonArray {}) })

        val request = server.recordedRequests.single()
        assertEquals("PATCH", request.method)
        assertEquals("/global/config", request.path)
    }

    @Test
    fun mcpDetailParsesScopeStatusAndShadowedEntries() {
        server.stub(
            "/mcp/detail",
            body = """
                {"servers": {
                  "alpha": {"config": {"type": "remote", "url": "https://a"},
                            "scope": "global",
                            "status": {"status": "connected"}},
                  "beta":  {"config": {"type": "local"},
                            "scope": "global",
                            "status": {"status": "failed", "error": "boom"}},
                  "shadow": {"config": {}, "scope": "project", "overridden": true}
                }}
            """.trimIndent(),
        )
        val detail = api.mcpDetail("/dir")

        assertEquals(listOf("alpha", "beta", "shadow"), detail.map { it.name })
        val alpha = detail[0]
        assertEquals("global", alpha.scope)
        assertFalse(alpha.overridden)
        assertEquals("connected", alpha.status)
        assertNull(alpha.statusError)
        val beta = detail[1]
        assertEquals("failed", beta.status)
        assertEquals("boom", beta.statusError)
        assertTrue(detail[2].overridden)
        assertTrue(server.recordedRequests.single().query!!.startsWith("directory=%2Fdir"))
    }

    @Test
    fun mcpDetailSendsRevealFlagWhenAsked() {
        server.stub("/mcp/detail", body = """{"servers":{}}""")
        api.mcpDetail("/dir", reveal = true)

        assertTrue(server.recordedRequests.single().query!!.contains("reveal=true"))
    }

    @Test
    fun mcpDetailReturnsEmptyForUnexpectedPayload() {
        server.stub("/mcp/detail", body = """{"nope": 1}""")
        assertTrue(api.mcpDetail("/dir").isEmpty())
    }

    @Test
    fun mcpToolsParsesToolsAndParameters() {
        server.stub(
            "/mcp/alpha/tools",
            body = """
                {"name": "alpha", "status": {"status": "connected"}, "tools": [
                  {"id": "t1", "name": "fs_read", "description": "Reads files",
                   "parameters": [{"name": "path", "description": "The path", "required": true}]},
                  {"name": "bare"}
                ]}
            """.trimIndent(),
        )
        val tools = api.mcpTools("alpha", "/dir")

        assertEquals("alpha", tools.name)
        assertEquals("connected", tools.status)
        assertEquals(2, tools.tools.size)
        val first = tools.tools[0]
        assertEquals("fs_read", first.name)
        assertEquals("Reads files", first.description)
        assertEquals(DevEcoHttpApi.McpToolParameter("path", "The path", true), first.parameters.single())
        val bare = tools.tools[1]
        assertEquals("bare", bare.id)
        assertEquals("", bare.description)
        assertTrue(bare.parameters.isEmpty())
    }

    @Test
    fun mcpToolsThrowsOnInvalidPayload() {
        server.stub("/mcp/alpha/tools", body = "[]")
        assertThrows(IOException::class.java) { api.mcpTools("alpha", "/dir") }
    }

    @Test
    fun putMcpSendsConfigAndGlobalScope() {
        api.putMcp("alpha", buildJsonObject { put("type", "remote") }, "/dir", 42)

        val request = server.recordedRequests.single()
        assertEquals("PUT", request.method)
        assertEquals("/mcp/alpha", request.path)
        assertEquals("directory=%2Fdir", request.query)
        assertTrue(request.body.contains("\"scope\":\"global\""))
        assertTrue(request.body.contains("\"type\":\"remote\""))
    }

    @Test
    fun setMcpEnabledPutsBooleanPayload() {
        api.setMcpEnabled("alpha", false, "/dir", 42)

        val request = server.recordedRequests.single()
        assertEquals("PUT", request.method)
        assertEquals("/mcp/alpha/enabled", request.path)
        assertTrue(request.body.contains("\"enabled\":false"))
    }

    @Test
    fun deleteMcpSendsGlobalScopeQuery() {
        server.stub("/mcp/alpha", body = "true")

        assertTrue(api.deleteMcp("alpha", "/dir"))

        val request = server.recordedRequests.single()
        assertEquals("DELETE", request.method)
        assertEquals("/mcp/alpha", request.path)
        assertTrue(request.query!!.contains("scope=global"))
        assertTrue(request.query!!.contains("directory=%2Fdir"))
    }

    @Test
    fun revertMessageSendsCheckConflictsOnlyWhenRequested() {
        server.stub(
            "/session",
            body = """{"revert":{"messageID":"m1","snapshot":"snap1","files":["a.txt"]}}""",
        )

        val result = api.revertMessage("s1", "m1", "/dir", checkConflicts = true)

        val request = server.recordedRequests.single()
        assertEquals("POST", request.method)
        assertEquals("/session/s1/revert", request.path)
        assertTrue(request.body.contains("\"checkConflicts\":true"))
        assertFalse(request.body.contains("skipFiles"))
        assertTrue(result.applied)
        assertTrue(result.filesKnown)
        assertEquals(listOf("a.txt"), result.files)
    }

    @Test
    fun revertMessageOmitsCheckConflictsByDefault() {
        api.revertMessage("s1", "m1", "/dir")

        val request = server.recordedRequests.single()
        assertEquals("/session/s1/revert", request.path)
        assertFalse(request.body.contains("checkConflicts"))
        assertFalse(request.body.contains("skipFiles"))
    }

    @Test
    fun sessionFinalAssistantMapsAFinalizedCleanAssistantMessage() {
        server.stub(
            "/session/s1/message",
            body = """
                [{"id":"m2","info":{"role":"assistant","time":{"created":20,"completed":21}},"parts":[{"type":"text","text":"all done"}]},
                 {"id":"m1","info":{"role":"user","time":{"created":10,"completed":11}},"parts":[]}]
            """.trimIndent(),
        )

        assertEquals(
            DevEcoHttpApi.SubagentProbeOutcome.Finalized("completed", "all done"),
            api.sessionFinalAssistant("s1", "/dir"),
        )
    }

    @Test
    fun sessionFinalAssistantMapsAFinalizedErrorToErrorWithReasonFallback() {
        server.stub(
            "/session/s1/message",
            body = """
                [{"id":"m1","info":{"role":"assistant","time":{"created":10,"completed":11},
                 "error":{"name":"UnknownError","data":{"message":"model busy"}}},"parts":[]}]
            """.trimIndent(),
        )

        assertEquals(
            DevEcoHttpApi.SubagentProbeOutcome.Finalized("error", "model busy"),
            api.sessionFinalAssistant("s1", "/dir"),
        )
    }

    @Test
    fun sessionFinalAssistantMapsMessageAbortedErrorToCancelled() {
        server.stub(
            "/session/s1/message",
            body = """
                [{"id":"m1","info":{"role":"assistant","time":{"created":10,"completed":11},
                 "error":{"name":"MessageAbortedError","data":{}}},"parts":[{"type":"text","text":"partial"}]}]
            """.trimIndent(),
        )

        assertEquals(
            DevEcoHttpApi.SubagentProbeOutcome.Finalized("cancelled", "partial"),
            api.sessionFinalAssistant("s1", "/dir"),
        )
    }

    @Test
    fun sessionFinalAssistantTreatsAnUnfinalizedMessageAsNotFinalized() {
        // A live abort whose finalization stamp lags the idle event: the probe
        // must produce no settle state, so neither settle path ever folds it.
        server.stub(
            "/session/s1/message",
            body = """
                [{"id":"m1","info":{"role":"assistant","time":{"created":10}},"parts":[{"type":"text","text":"partial"}]}]
            """.trimIndent(),
        )

        assertEquals(DevEcoHttpApi.SubagentProbeOutcome.NotFinalized, api.sessionFinalAssistant("s1", "/dir"))
    }

    @Test
    fun sessionFinalAssistantTreatsAMissingAssistantMessageAsNotFinalized() {
        server.stub("/session/s1/message", body = "[]")
        server.stub(
            "/session/s2/message",
            body = """[{"id":"m0","info":{"role":"user","time":{"created":10,"completed":11}},"parts":[]}]""",
        )

        assertEquals(DevEcoHttpApi.SubagentProbeOutcome.NotFinalized, api.sessionFinalAssistant("s1", "/dir"))
        assertEquals(DevEcoHttpApi.SubagentProbeOutcome.NotFinalized, api.sessionFinalAssistant("s2", "/dir"))
    }

    @Test
    fun sessionFinalAssistantMapsTransportFailureToProbeFailed() {
        server.stub("/session/s1/message", status = 500)
        server.stub("/session/s2/message", body = """{"not":"an array"}""")

        assertEquals(DevEcoHttpApi.SubagentProbeOutcome.ProbeFailed, api.sessionFinalAssistant("s1", "/dir"))
        assertEquals(DevEcoHttpApi.SubagentProbeOutcome.ProbeFailed, api.sessionFinalAssistant("s2", "/dir"))
    }

    @Test
    fun fileCaptureVersionKeepsEmptyContentVersion() {
        val versionId = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        server.stub(
            "/session/s1/file-capture/version/$versionId",
            body = """{"versionId":"$versionId","data":""}""",
        )

        val bytes = api.fileCaptureVersion("s1", versionId, "/dir")

        assertTrue(bytes != null)
        assertEquals(0, bytes!!.size)
        assertEquals("directory=%2Fdir", server.recordedRequests.single().query)
    }

    @Test
    fun fileCaptureVersionDecodesNonEmptyContentVersion() {
        val versionId = "f075c7793e2a3429d0fc0136ecb9d5dc51b9202f24b568f7d3be447f7b2a239b"
        val content = "第一行\n第二行\n".toByteArray(StandardCharsets.UTF_8)
        val encoded = Base64.getEncoder().encodeToString(content)
        server.stub(
            "/session/s1/file-capture/version/$versionId",
            body = """{"versionId":"$versionId","data":"$encoded"}""",
        )

        val bytes = api.fileCaptureVersion("s1", versionId, "/dir")

        assertTrue(content.contentEquals(bytes))
    }

    @Test
    fun fileCaptureVersionReturnsNullWhenVersionIsAbsentOrNullPayload() {
        server.stub("/session/s1/file-capture/version/absent", body = "null")
        server.stub(
            "/session/s1/file-capture/version/null-data",
            body = """{"versionId":"null-data","data":null}""",
        )

        assertNull(api.fileCaptureVersion("s1", "absent", "/dir"))
        assertNull(api.fileCaptureVersion("s1", "null-data", "/dir"))
    }

    @Test
    fun writeIntoEmptyFileImportsCardFromHttpCaptureVersions() {
        val root = tmp.root.toPath()
        val emptyVersion = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val content = "第一行\n第二行\n".toByteArray(StandardCharsets.UTF_8)
        val afterVersion = MessageDigest.getInstance("SHA-256").digest(content)
            .joinToString("") { "%02x".format(it) }
        server.stub(
            "/session/s1/file-capture/version/$emptyVersion",
            body = """{"versionId":"$emptyVersion","data":""}""",
        )
        server.stub(
            "/session/s1/file-capture/version/$afterVersion",
            body = """{"versionId":"$afterVersion","data":"${Base64.getEncoder().encodeToString(content)}"}""",
        )
        server.stub(
            "/session/s1/file-capture",
            body = """
                [{"captureId":"c1","messageId":"m1","callId":"call-1","adapter":"write","committed":true,
                  "files":[{"pathRaw":"u.md","operation":"UPDATE",
                            "beforeVersionId":"$emptyVersion","afterVersionId":"$afterVersion"}]}]
            """.trimIndent(),
        )
        val source = HttpFileCaptureSource(
            protocol = { FileCaptureProtocol(1, captureEnabled = true, known = true, reachable = true) },
            receipts = { sessionId -> api.fileCaptures(sessionId, root.toString()) },
            version = { sessionId, versionId -> api.fileCaptureVersion(sessionId, versionId, root.toString()) },
        )
        val ledger = FileChangeLedger.forDirectory(
            root.resolve("ledger"),
            "s1",
            root,
            source,
            FileLedgerLimits.configured(),
        )
        ledger.markMessage("main", "m1")
        Files.write(root.resolve("u.md"), content)

        val notices = ledger.completeToolCall("call-1", "m1", "main")

        assertTrue(notices.isEmpty())
        val change = ledger.projectTurn("main", "m1").single()
        assertEquals("u.md", change.path)
        assertEquals(2, change.additions)
        assertEquals(0, change.deletions)
        assertEquals(true, change.beforeExists)
        assertEquals("", change.beforeText)
        assertEquals("第一行\n第二行\n", change.afterText)
        assertTrue(Files.exists(root.resolve("ledger/versions").resolve(emptyVersion)))
    }

    private class Recorded(
        val method: String,
        val path: String,
        val query: String?,
        val body: String,
        val headers: Map<String, List<String>>,
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    }

    /**
     * Loopback HTTP stub: records every incoming request and answers from the
     * longest matching path-prefix stub; unstubbed paths get `200 {}` so that
     * write-style calls succeed without per-test boilerplate.
     */
    private class StubServer {
        private val responses = ConcurrentHashMap<String, Pair<Int, String>>()
        private val requests = CopyOnWriteArrayList<Recorded>()
        private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        val baseUrl: String
            get() = "http://127.0.0.1:${http.address.port}"

        val recordedRequests: List<Recorded>
            get() = requests

        init {
            http.createContext("/") { exchange -> dispatch(exchange) }
            http.start()
        }

        fun stub(pathPrefix: String, status: Int = 200, body: String = "{}") {
            responses[pathPrefix] = status to body
        }

        fun stop() {
            http.stop(0)
        }

        private fun dispatch(exchange: HttpExchange) {
            val body = exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            val recorded = Recorded(
                exchange.requestMethod,
                exchange.requestURI.rawPath,
                exchange.requestURI.rawQuery,
                body,
                exchange.requestHeaders,
            )
            requests.add(recorded)
            val response = responses.entries
                .filter { recorded.path.startsWith(it.key) }
                .maxByOrNull { it.key.length }
                ?.value ?: (200 to "{}")
            val bytes = response.second.toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(response.first, if (bytes.isEmpty()) -1L else bytes.size.toLong())
            if (bytes.isNotEmpty()) {
                exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        }
    }
}
