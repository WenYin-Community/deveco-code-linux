package org.deveco.code.acp

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.MessageId
import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.PermissionOptionId
import com.agentclientprotocol.model.PermissionOptionKind
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionRequest
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import com.intellij.openapi.application.ApplicationManager
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import kotlinx.coroutines.runBlocking
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.model.conversation.ActivityResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Platform-fixture unit tests for [AcpClientService]: the per-project facade
 * over [SharedAcpBackend]. Covers the disconnected (no spawnable CLI)
 * behavior — query defaults, prompt error tracking with abnormal-session
 * marking, listener fan-out, permission handler chain, and graceful
 * connect/disconnect. Session routing with a live agent subprocess is
 * covered by integration testing.
 */
class AcpClientServiceTest : LightPlatformTestCase() {

    private lateinit var serviceInstance: AcpClientService

    override fun setUp() {
        super.setUp()
        // plugin.xml-declared services (post-0.3.1, AcpClientService and
        // SharedAcpBackend are no longer light services) are not resolvable in
        // the bare test platform: register the app backend, then wire the
        // project facade through the project container so getService lookups
        // behave like production.
        (ApplicationManager.getApplication() as ComponentManagerImpl).replaceServiceInstance(
            SharedAcpBackend::class.java,
            SharedAcpBackend(),
            testRootDisposable,
        )
        serviceInstance = AcpClientService(getProject())
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            AcpClientService::class.java,
            serviceInstance,
            testRootDisposable,
        )
    }

    private fun service(): AcpClientService = getProject().getService(AcpClientService::class.java)

    private fun sampleUpdate(): AcpSessionUpdate =
        AcpSessionUpdate(SessionId("sess-1"), SessionUpdate.UserMessageChunk(ContentBlock.Text("hi"), MessageId("m-1")))

    private fun permissionRequest(): RequestPermissionRequest = RequestPermissionRequest(
        SessionId("sess-1"),
        SessionUpdate.ToolCallUpdate(ToolCallId("tc-1"), "Read file", ToolKind.READ, ToolCallStatus.PENDING),
        listOf(PermissionOption(PermissionOptionId("opt-1"), "Allow once", PermissionOptionKind.ALLOW_ONCE)),
    )

    fun testProjectServiceLookupReturnsSameInstance() {
        assertSame(service(), service())
    }

    fun testExitSnapshotDoesNotWaitForBackendMonitor() {
        val backend = ApplicationManager.getApplication().getService(SharedAcpBackend::class.java)
        val facade = service()
        val attachment = backend.attach(facade)
        try {
            assertSame(attachment, backend.attach(facade))
            synchronized(backend) {
                val snapshot = CompletableFuture.supplyAsync { backend.attachedFacades() }
                assertEquals(listOf(facade), snapshot.get(5, TimeUnit.SECONDS))
            }
        } finally {
            attachment.dispose()
        }
        assertTrue(backend.attachedFacades().isEmpty())
    }

    fun testDisconnectedQueryDefaults() {
        val service = service()

        assertFalse(service.isConnected())
        assertEquals(SharedAcpBackend.ConnectionState.STOPPED, service.connectionState())
        assertEquals("Not connected", service.statusText())
        assertNull(service.activeSessionIds())
        assertTrue(service.modelCatalog().isEmpty())
        assertTrue(service.availableProviders().isEmpty())
        assertTrue(service.mcpServerStatuses().isEmpty())
        assertTrue(service.skillEntries().isEmpty())
        assertTrue(service.sessionDiff("sess-1").isEmpty())
    }

    fun testPromptOnDisconnectedBackendReportsErrorAndMarksSessionAbnormal() {
        val service = service()
        val abnormal = mutableListOf<String>()
        service.addOnAbnormalChanged { abnormal.add(it) }
        val results = mutableListOf<ActivityResult>()

        service.prompt("sess-x", "hello", onDone = { results.add(it) })

        assertEquals(1, results.size)
        val result = results.single()
        assertTrue(result is ActivityResult.Failed)
        assertTrue((result as ActivityResult.Failed).error.message!!.contains("not connected"))
        assertFalse(service.isSessionRunning("sess-x"))
        assertTrue(SessionStorage.abnormalIds(getProject()).contains("sess-x"))
        assertEquals(listOf("sess-x"), abnormal)
        assertTrue(service.lastDurationSnapshot().containsKey("sess-x"))
    }

    fun testCancelSessionWithoutConnectionIsANoop() {
        service().cancelSession("sess-x")
    }

    /**
     * A live connection whose session map is empty models a backend restart:
     * the UI still holds a durable session, but the fresh process never loaded
     * it. The prompt must attempt a re-load instead of failing synchronously
     * with "ACP session is not loaded". The fake connection has no protocol
     * client, so the re-load RPC itself fails — that failure (not the
     * synchronous rejection) is what the caller must receive.
     */
    fun testPromptOnUnloadedSessionAttemptsReloadInsteadOfImmediateRejection() {
        val service = service()
        val connection = installConnectionWithUnloadedSessions()
        try {
            val results = CopyOnWriteArrayList<ActivityResult>()

            service.prompt("sess-x", "hello", onDone = { results.add(it) })

            val deadline = System.currentTimeMillis() + 10_000
            while (results.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(1, results.size)
            val result = results.single()
            assertTrue(result is ActivityResult.Failed)
            val error = (result as ActivityResult.Failed).error
            assertTrue(error.message!!.contains("ACP client is not connected"))
            assertFalse(service.isSessionRunning("sess-x"))
            assertTrue(SessionStorage.abnormalIds(getProject()).contains("sess-x"))
        } finally {
            uninstallConnection(connection)
        }
    }

    private fun installConnectionWithUnloadedSessions(): AcpClientConnection {
        val connection = AcpClientConnection(
            System.getProperty("java.io.tmpdir"),
            sessionUpdateConsumer = {},
            permissionHandler = { null },
        )
        val processField = AcpClientConnection::class.java.getDeclaredField("process")
        processField.isAccessible = true
        processField.set(connection, aliveStubProcess())
        connectionRef().set(connection)
        return connection
    }

    private fun uninstallConnection(connection: AcpClientConnection) {
        connectionRef().set(null)
        connection.dispose()
    }

    private fun connectionRef(): AtomicReference<AcpClientConnection> {
        val backend = ApplicationManager.getApplication().getService(SharedAcpBackend::class.java)
        val field = SharedAcpBackend::class.java.getDeclaredField("connectionRef")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(backend) as AtomicReference<AcpClientConnection>
    }

    private fun aliveStubProcess(): Process = object : Process() {
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() {}
        override fun isAlive(): Boolean = true
    }

    fun testSessionUpdateListenersReceivePublishedUpdates() {
        val service = service()
        val received = mutableListOf<AcpSessionUpdate>()
        service.addSessionListener { received.add(it) }

        val update = sampleUpdate()
        service.publishSessionUpdate(update)

        assertEquals(listOf(update), received)
    }

    fun testRemovedSessionListenerStopsReceivingUpdates() {
        val service = service()
        val received = mutableListOf<AcpSessionUpdate>()
        val listener: (AcpSessionUpdate) -> Unit = { received.add(it) }
        service.addSessionListener(listener)
        service.publishSessionUpdate(sampleUpdate())
        service.removeSessionListener(listener)
        service.publishSessionUpdate(sampleUpdate())

        assertEquals(1, received.size)
    }

    fun testFailingListenerDoesNotPreventDeliveryToOthers() {
        val service = service()
        val received = mutableListOf<AcpSessionUpdate>()
        service.addSessionListener { throw RuntimeException("listener boom") }
        service.addSessionListener { received.add(it) }

        service.publishSessionUpdate(sampleUpdate())

        assertEquals(1, received.size)
    }

    fun testPermissionRequestDefaultsToCancelledWithoutHandlers() {
        val response = runBlocking { service().requestPermission(permissionRequest()) }

        assertSame(RequestPermissionOutcome.Cancelled, response.outcome)
    }

    fun testFirstRespondingPermissionHandlerWins() {
        val service = service()
        val cancelled = RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
        val seen = mutableListOf<RequestPermissionRequest>()
        service.addPermissionHandler { request ->
            seen.add(request)
            null
        }
        service.addPermissionHandler { _ -> cancelled }

        val response = runBlocking { service.requestPermission(permissionRequest()) }

        assertSame(cancelled, response)
        assertEquals(1, seen.size)
    }

    fun testConnectWithoutSpawnableCliFailsGracefully() {
        val service = service()
        // Corrupt the executable header so spawning fails fast and
        // deterministically on Windows, macOS and Linux. Permission bits alone
        // are not enough on Windows.
        val binary = File(CliBinaryExtractor.extract())
        val header = binary.inputStream().use { it.readNBytes(4_096) }
        check(header.isNotEmpty()) { "extracted CLI is empty" }
        try {
            RandomAccessFile(binary, "rw").use { it.write(ByteArray(header.size)) }
            assertFalse(service.connect())

            assertEquals(SharedAcpBackend.ConnectionState.FAILED, service.connectionState())
            assertTrue(service.statusText().contains("unavailable"))
            assertFalse(service.isConnected())
        } finally {
            RandomAccessFile(binary, "rw").use {
                it.seek(0)
                it.write(header)
            }
            service.disconnect()
        }
    }

    fun testDisconnectWithoutConnectionIsIdempotent() {
        val service = service()

        service.disconnect()
        service.disconnect()

        assertFalse(service.isConnected())
    }
}
