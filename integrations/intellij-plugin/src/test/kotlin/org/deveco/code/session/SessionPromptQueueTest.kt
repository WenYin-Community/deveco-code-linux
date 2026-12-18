package org.deveco.code.session

import com.intellij.openapi.application.ApplicationManager
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.SharedAcpBackend
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.deveco.code.util.PluginStateFiles
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.nio.file.Files
import java.nio.file.Paths
import java.util.Comparator

class SessionPromptQueueTest : LightPlatformTestCase() {

    private lateinit var service: AcpClientService
    private lateinit var modelStore: SessionModelStore
    private lateinit var viewStateStore: SessionViewStateStore
    private lateinit var controller: SessionController

    override fun setUp() {
        super.setUp()
        deleteViewStateDirectory()
        (ApplicationManager.getApplication() as ComponentManagerImpl).replaceServiceInstance(
            SharedAcpBackend::class.java,
            SharedAcpBackend(),
            testRootDisposable,
        )
        service = AcpClientService(getProject())
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            AcpClientService::class.java,
            service,
            testRootDisposable,
        )
        viewStateStore = SessionViewStateStore(getProject())
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            SessionViewStateStore::class.java,
            viewStateStore,
            testRootDisposable,
        )
        modelStore = SessionModelStore(getProject())
        controller = newController()
    }

    override fun tearDown() {
        controller.dispose()
        super.tearDown()
    }

    private fun deleteViewStateDirectory() {
        val root = PluginStateFiles.path(getProject(), "session-view-state")
        if (!Files.exists(root)) return
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    private fun newController(): SessionController =
        SessionController("s1", service, modelStore, null, getProject(), null, null)

    fun testEnqueuePersistsFifoWithAttachmentsAndReferences() {
        val attachment = PromptPart.Resource.Blob(
            uri = pathToPromptUri(Paths.get("tmp", "notes.txt").toAbsolutePath().normalize().toString()),
            name = "notes.txt",
            mimeType = "text/plain",
            base64Content = "aGVsbG8=",
        )
        val reference = FileReference(
            Paths.get("src", "Main.ets").toAbsolutePath().normalize().toString(),
            2,
            4,
        )
        val referencePart = PromptPart.ResourceLink(
            uri = pathToPromptUri(reference.path, reference.startLine..reference.endLine),
            name = reference.fileName,
        )

        controller.enqueuePrompt("first", listOf(attachment, referencePart))
        controller.enqueuePrompt("second")

        assertEquals(listOf("first", "second"), controller.queuedPrompts.map { it.text })
        assertEquals(listOf(attachment), controller.queuedPrompts[0].attachments)
        assertEquals(listOf(reference), controller.queuedPrompts[0].fileReferences)
        assertEquals(2, viewStateStore.get("s1")?.queuedPrompts?.size)
    }

    fun testSendFirstWhileRunningOnlyReordersAndDoesNotStop() {
        controller.chatSession.status.serverTurnChanged(true)
        controller.enqueuePrompt("first")
        controller.enqueuePrompt("second")
        val selected = controller.enqueuePrompt("third")

        controller.sendQueuedPromptNow(selected.id)

        assertEquals(listOf("third", "first", "second"), controller.queuedPrompts.map { it.text })
        assertTrue(controller.chatSession.status.serverTurn)
        assertFalse(controller.chatSession.status.stopping)
    }

    fun testSendFirstWhileRunningSteersFrontItem() {
        controller.chatSession.status.serverTurnChanged(true)
        val front = controller.enqueuePrompt("first")
        controller.enqueuePrompt("second")

        controller.sendQueuedPromptNow(front.id)

        assertEquals(listOf("second"), controller.queuedPrompts.map { it.text })
        assertEquals(listOf("second"), viewStateStore.get("s1")?.queuedPrompts?.map { it.text })
        assertTrue(controller.chatSession.status.serverTurn)
        assertFalse(controller.chatSession.status.stopping)
    }

    fun testMoveReordersAndPersistsQueue() {
        controller.enqueuePrompt("first")
        controller.enqueuePrompt("second")
        controller.enqueuePrompt("third")

        controller.moveQueuedPrompt(2, 0)

        assertEquals(listOf("third", "first", "second"), controller.queuedPrompts.map { it.text })
        assertEquals(
            listOf("third", "first", "second"),
            viewStateStore.get("s1")?.queuedPrompts?.map { it.text },
        )
    }

    fun testEditRemovesItemAndExposesItForComposerRecall() {
        controller.enqueuePrompt("first")
        val edited = controller.enqueuePrompt("second")
        controller.enqueuePrompt("third")

        controller.editQueuedPrompt(edited.id)

        assertEquals(listOf("first", "third"), controller.queuedPrompts.map { it.text })
        assertEquals(edited, controller.queuedPromptToEdit)
        assertEquals(2, viewStateStore.get("s1")?.queuedPrompts?.size)
    }

    fun testSendNowMovesSelectedItemToFront() {
        controller.enqueuePrompt("first")
        controller.enqueuePrompt("second")
        val selected = controller.enqueuePrompt("third")

        controller.sendQueuedPromptNow(selected.id)

        assertEquals("third", controller.queuedPrompts.first().text)
        assertEquals(3, controller.queuedPrompts.size)
    }

    fun testRemoveDeletesOnlySelectedItem() {
        controller.enqueuePrompt("first")
        val removed = controller.enqueuePrompt("second")
        controller.enqueuePrompt("third")

        controller.removeQueuedPrompt(removed.id)

        assertEquals(listOf("first", "third"), controller.queuedPrompts.map { it.text })
        assertEquals(listOf("first", "third"), viewStateStore.get("s1")?.queuedPrompts?.map { it.text })
    }

    fun testQueuedPromptsRestoreFromViewState() {
        controller.enqueuePrompt("first")
        controller.enqueuePrompt("second")

        val restored = SessionController(
            "s1",
            service,
            modelStore,
            viewStateStore.get("s1"),
            getProject(),
            null,
            null,
        )
        try {
            assertEquals(listOf("first", "second"), restored.queuedPrompts.map { it.text })
        } finally {
            restored.dispose()
        }
    }
}
