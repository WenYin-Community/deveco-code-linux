package org.deveco.code.session

import com.intellij.mock.MockFileDocumentManagerImpl
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.util.ui.UIUtil
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.acp.SharedAcpBackend
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.session.ledger.FileCaptureRoot
import org.deveco.code.session.ledger.FileChangeLedger
import org.deveco.code.session.ledger.FileLedgerStore
import org.deveco.code.session.ledger.LedgerEvent
import org.deveco.code.session.ledger.LedgerPathLocked
import org.deveco.code.session.ledger.PathMutationLocks
import org.deveco.code.session.ledger.TYPE_MESSAGE_OPERATION
import org.deveco.code.session.ledger.TYPE_MESSAGE_OPERATION_DONE
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.tool.ToolEditTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Comparator
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.intellij.util.Function as IdeaFunction

/**
 * Exercises the rejected-edit file compensation inside a real [SessionController]
 * against a loopback HTTP stub, so the retained lock and unsettled
 * `message-restore-operation` are verified through the same finalization path
 * production uses.
 */
class SessionControllerEditCompensationTest : LightPlatformTestCase() {

    private lateinit var shared: SharedAcpBackend
    private lateinit var service: AcpClientService
    private lateinit var modelStore: SessionModelStore
    private lateinit var controller: SessionController
    private lateinit var basePath: Path
    private var server: HttpServer? = null
    private val serverExecutor = Executors.newSingleThreadExecutor()
    private var previousCaptureRoot: String? = null
    private var captureRoot: Path? = null
    private val requests = Collections.synchronizedList(ArrayList<String>())

    @Volatile
    private var onRevert: () -> Unit = {}

    override fun setUp() {
        super.setUp()
        basePath = Path.of(getProject().basePath!!)
        Files.createDirectories(basePath)
        captureRoot = Files.createTempDirectory("deveco-edit-compensation-locks-")
        previousCaptureRoot = System.setProperty("deveco.fileCaptureRoot", captureRoot.toString())
        shared = SharedAcpBackend()
        (ApplicationManager.getApplication() as ComponentManagerImpl).replaceServiceInstance(
            SharedAcpBackend::class.java,
            shared,
            testRootDisposable,
        )
        service = AcpClientService(getProject())
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            AcpClientService::class.java,
            service,
            testRootDisposable,
        )
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            DevEcoSessionActions::class.java,
            DevEcoSessionActions(getProject()),
            testRootDisposable,
        )
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            SessionViewStateStore::class.java,
            SessionViewStateStore(getProject()),
            testRootDisposable,
        )
        modelStore = SessionModelStore(getProject())
        controller = SessionController(
            "edit-compensation-${System.nanoTime()}",
            service,
            modelStore,
            null,
            getProject(),
        )
    }

    override fun tearDown() {
        try {
            controller.dispose()
            server?.stop(0)
            serverExecutor.shutdownNow()
            if (previousCaptureRoot == null) {
                System.clearProperty("deveco.fileCaptureRoot")
            } else {
                System.setProperty("deveco.fileCaptureRoot", previousCaptureRoot!!)
            }
            captureRoot?.let { root ->
                runCatching {
                    Files.walk(root).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                    }
                }
            }
        } finally {
            super.tearDown()
        }
    }

    fun testRejectedEditKeepsOperationAndLocksWhenCompensationFails() {
        startFakeApi()
        val file = prepareEditScenario()
        val hooked = AtomicBoolean(false)
        onRevert = {
            if (hooked.compareAndSet(false, true)) {
                Files.writeString(file, "external")
                ApplicationManager.getApplication().invokeAndWait {
                    controller.chatSession.status.updateReady(false)
                }
            }
        }

        assertTrue(controller.submitEditedPrompt())
        waitUntil(diagnostics = { stateDump(file) }) {
            val (operationId, locks) = retainedOperation()
            operationId != null && locks != null && !controller.editSubmitting
        }

        val events = ledgerEvents()
        val operation = events.single { it.type == TYPE_MESSAGE_OPERATION }
        assertTrue(
            events.none { it.type == TYPE_MESSAGE_OPERATION_DONE && it.transactionId == operation.transactionId },
        )
        val (retainedId, retainedLocks) = retainedOperation()
        assertEquals(operation.transactionId, retainedId)
        assertNotNull(retainedLocks)
        assertEquals("external", Files.readString(file))
        assertLockHeld(file)

        controller.dispose()
        assertFalse(Files.exists(lockDirectory(file)))
    }

    fun testDisposedEditLeavesOperationUnresolvedWhenCompensationFails() {
        startFakeApi()
        val file = prepareEditScenario()
        val hooked = AtomicBoolean(false)
        onRevert = {
            if (hooked.compareAndSet(false, true)) {
                Files.writeString(file, "external")
                ApplicationManager.getApplication().invokeAndWait { controller.dispose() }
            }
        }

        assertTrue(controller.submitEditedPrompt())
        waitUntil(diagnostics = { stateDump(file) }) {
            !Files.exists(lockDirectory(file)) &&
                ledgerEvents().any { it.type == TYPE_MESSAGE_OPERATION } &&
                requests.any { it.endsWith("/unrevert") }
        }
        UIUtil.dispatchAllInvocationEvents()
        Thread.sleep(100)
        UIUtil.dispatchAllInvocationEvents()
        waitUntil(diagnostics = { stateDump(file) }) {
            !Files.exists(lockDirectory(file))
        }

        val events = ledgerEvents()
        val operation = events.single { it.type == TYPE_MESSAGE_OPERATION }
        assertTrue(
            events.none { it.type == TYPE_MESSAGE_OPERATION_DONE && it.transactionId == operation.transactionId },
        )
        assertFalse(stateDump(file), Files.exists(lockDirectory(file)))
    }

    fun testPreviewEditRestoreListsChangedFile() {
        startFakeApi()
        val file = prepareEditScenario()

        val preview = controller.previewEditedPromptRestore(SERVER_MESSAGE_ID)

        assertNotNull(preview)
        assertEquals(EditPromptRestoreKind.RESTORE, preview!!.kind)
        assertEquals(listOf(file.fileName.toString()), preview.files)
    }

    fun testPreviewEditRestoreBlocksUnsavedDocumentFromBackgroundThread() {
        startFakeApi()
        val file = prepareEditScenario()
        val virtualFile = ReadAction.compute<VirtualFile?, RuntimeException> {
            LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file.toFile())
        }
        assertNotNull(virtualFile)
        val documentKey = Key.create<Document>("deveco.test.unsavedDocument")
        val unsavedDocument = EditorFactory.getInstance().createDocument("unsaved")
        virtualFile!!.putUserData(documentKey, unsavedDocument)
        val documents = object : MockFileDocumentManagerImpl(
            documentKey,
            IdeaFunction<CharSequence, Document> { text ->
                EditorFactory.getInstance().createDocument(text)
            },
        ) {
            override fun isDocumentUnsaved(document: Document): Boolean = document === unsavedDocument
        }
        (ApplicationManager.getApplication() as ComponentManagerImpl).replaceServiceInstance(
            FileDocumentManager::class.java,
            documents,
            testRootDisposable,
        )

        val preview = CompletableFuture.supplyAsync {
            controller.previewEditedPromptRestore(SERVER_MESSAGE_ID)
        }.get(10, TimeUnit.SECONDS)

        assertNotNull(preview)
        assertEquals(EditPromptRestoreKind.BLOCKED, preview!!.kind)
        assertTrue(preview.files.contains(file.fileName.toString()))
    }

    private fun prepareEditScenario(): Path {
        val file = basePath.resolve("compensation-${System.nanoTime()}.txt")
        Files.writeString(file, "v0")
        controller.fileLedger.markMessage("main", SERVER_MESSAGE_ID)
        controller.fileLedger.beginToolCall(
            "call-1",
            SERVER_MESSAGE_ID,
            "edit",
            listOf(ToolEditTracker.FileEdit(file.fileName.toString(), 0, 0)),
        )
        Files.writeString(file, "v1")
        controller.fileLedger.completeToolCall("call-1")
        val plan = controller.fileLedger.prepareMessageRestore("main", SERVER_MESSAGE_ID, SERVER_MESSAGE_ID)
        assertTrue(
            "Expected a file restore plan, got actions=${plan.actions} items=${plan.items}",
            plan.actions.isNotEmpty(),
        )

        controller.chatSession.status.updateReady(true)
        val prompt = controller.conversationThread.appendUser(
            ConversationInput.text("u1", "hello"),
            sourceMessageId = SERVER_MESSAGE_ID,
        )
        controller.beginEditPrompt(prompt)
        assertNotNull(controller.editingPrompt)
        controller.editingPrompt!!.draft.text = "edited prompt"
        return file
    }

    private fun startFakeApi() {
        val fake = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        fake.createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            val path = exchange.requestURI.path
            requests += "${exchange.requestMethod} $path"
            when {
                exchange.requestMethod == "GET" && path.endsWith("/file-capture") ->
                    respond(exchange, "[]")

                exchange.requestMethod == "GET" && path.endsWith("/file-capture/capabilities") ->
                    respond(exchange, """{"version":1,"enabled":false}""")

                exchange.requestMethod == "POST" && path.endsWith("/revert") -> {
                    onRevert()
                    respond(exchange, """{"revert":{"files":[]}}""")
                }

                else -> respond(exchange, "{}")
            }
        }
        fake.executor = serverExecutor
        fake.start()
        server = fake
        val api = DevEcoHttpApi("http://127.0.0.1:${fake.address.port}", null, null)
        val field = SharedAcpBackend::class.java.getDeclaredField("httpApi")
        field.isAccessible = true
        field.set(shared, api)
    }

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun ledgerEvents(): List<LedgerEvent> {
        val sessionDir = FileChangeLedger.sessionDirectory(getProject(), controller.sessionId)
        return FileLedgerStore(sessionDir, 2L * 1024 * 1024, 50L * 1024 * 1024).readEvents()
    }

    private fun retainedOperation(): Pair<String?, AutoCloseable?> {
        val controllerField = SessionController::class.java.getDeclaredField("retainedEditFileOperation")
        controllerField.isAccessible = true
        val operation = controllerField.get(controller)
        val idField = operation.javaClass.getDeclaredField("operationId")
        idField.isAccessible = true
        val locksField = operation.javaClass.getDeclaredField("locks")
        locksField.isAccessible = true
        return (idField.get(operation) as String?) to (locksField.get(operation) as AutoCloseable?)
    }

    private fun lockDirectory(file: Path): Path =
        FileCaptureRoot.resolve().resolve("locks").resolve(PathMutationLocks.normalizeKey(file))

    private fun assertLockHeld(file: Path) {
        val directory = lockDirectory(file)
        assertTrue("Expected a retained lock directory at $directory", Files.isDirectory(directory))
        val previousWait = System.setProperty("deveco.fileLockWaitMillis", "150")
        try {
            var locked = false
            try {
                PathMutationLocks.hold(listOf(file)).close()
            } catch (_: LedgerPathLocked) {
                locked = true
            }
            assertTrue("Expected the retained lock to reject a second holder", locked)
        } finally {
            if (previousWait == null) {
                System.clearProperty("deveco.fileLockWaitMillis")
            } else {
                System.setProperty("deveco.fileLockWaitMillis", previousWait)
            }
        }
    }

    private fun stateDump(file: Path): String {
        val (retainedId, locks) = retainedOperation()
        val types = runCatching { ledgerEvents().map { it.type } }.getOrElse { listOf("events-error:$it") }
        val content = runCatching { Files.readString(file) }.getOrElse { "error:$it" }
        return "submitting=${controller.editSubmitting} disposed=${controller.isDisposed} " +
            "revertPending=${controller.revertPending} uncertain=${controller.editUncertain} " +
            "editing=${controller.editingPrompt != null} retainedId=$retainedId locks=${locks != null} " +
            "lockDir=${Files.exists(lockDirectory(file))} content=$content events=$types requests=$requests"
    }

    private fun waitUntil(timeoutMillis: Long = 10_000, diagnostics: () -> String = { "" }, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (true) {
            UIUtil.dispatchAllInvocationEvents()
            if (condition()) return
            if (System.currentTimeMillis() >= deadline) {
                fail("Timed out waiting for edit compensation finalization: ${diagnostics()}")
            }
            Thread.sleep(15)
        }
    }

    private companion object {
        const val SERVER_MESSAGE_ID = "msg_edit_source"
    }
}
