package org.deveco.code.session.panel

import com.intellij.openapi.application.ApplicationManager
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.util.ui.UIUtil
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.SharedAcpBackend
import org.deveco.code.session.SessionController
import org.deveco.code.session.SessionControllerRegistry
import org.deveco.code.session.SessionModelStore
import org.deveco.code.session.SessionViewStateStore
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.util.PluginStateFiles
import java.nio.file.Files
import java.util.Comparator

/**
 * Lifecycle rules of the project-owned side-chat cache against a disconnected
 * [AcpClientService]: loaded-controller reuse, failed-load eviction (the main
 * registry's rule), store lifetime, and persisted owner lookup after eviction.
 */
class SideChatControllersTest : LightPlatformTestCase() {

    private lateinit var service: AcpClientService
    private lateinit var modelStore: SessionModelStore
    private lateinit var sideChats: SideChatControllers
    private lateinit var registry: SessionControllerRegistry

    override fun setUp() {
        super.setUp()
        Files.deleteIfExists(PluginStateFiles.path(getProject(), "sessions.properties"))
        deleteViewStateDirectory()
        Files.deleteIfExists(PluginStateFiles.globalPath("models.json"))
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
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            SessionViewStateStore::class.java,
            SessionViewStateStore(getProject()),
            testRootDisposable,
        )
        modelStore = SessionModelStore(getProject())
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            SessionModelStore::class.java,
            modelStore,
            testRootDisposable,
        )
        sideChats = SideChatControllers(getProject())
        registry = SessionControllerRegistry(getProject())
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            SideChatControllers::class.java,
            sideChats,
            testRootDisposable,
        )
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            SessionControllerRegistry::class.java,
            registry,
            testRootDisposable,
        )
    }

    override fun tearDown() {
        sideChats.dispose()
        registry.dispose()
        super.tearDown()
    }

    private fun deleteViewStateDirectory() {
        val root = PluginStateFiles.path(getProject(), "session-view-state")
        if (!Files.exists(root)) return
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    private fun markLoaded(controller: SessionController) {
        val field = SessionController::class.java.getDeclaredField("loadSucceeded")
        field.isAccessible = true
        field.set(controller, true)
    }

    fun testAcquireReusesLoadedControllerAndKeepsStore() {
        val firstToken = Any()
        val first = sideChats.acquire("owner", "side-1", 2, firstToken)
        markLoaded(first)
        val store = sideChats.store("side-1")
        assertNotNull(store)

        sideChats.detach("side-1", firstToken)
        UIUtil.dispatchAllInvocationEvents()
        val second = sideChats.acquire("owner", "side-1", 2, Any())

        assertSame(first, second)
        assertSame("the store survives detach/reattach", store, sideChats.store("side-1"))
        assertEquals("owner", sideChats.ownerOf("side-1"))
    }

    fun testDetachKeepsControllerWhileAnotherViewIsAttached() {
        val firstToken = Any()
        val secondToken = Any()
        val controller = sideChats.acquire("owner", "side-1", 2, firstToken)
        markLoaded(controller)
        sideChats.acquire("owner", "side-1", 2, secondToken)

        sideChats.detach("side-1", firstToken)
        sideChats.detach("side-1", Any())

        assertFalse("another editor still renders this side chat", controller.detached)
        assertSame(controller, sideChats.controller("side-1"))

        sideChats.detach("side-1", secondToken)

        assertTrue(controller.detached)
        assertSame(controller, sideChats.controller("side-1"))
    }

    fun testReleaseOwnerKeepsAttachedViewsAlive() {
        val firstToken = Any()
        val secondToken = Any()
        val controller = sideChats.acquire("owner", "side-1", 2, firstToken)
        markLoaded(controller)
        sideChats.acquire("owner", "side-1", 2, secondToken)

        sideChats.releaseOwner("owner")

        assertFalse("mounted views still own their attachments", controller.detached)

        sideChats.detach("side-1", firstToken)
        assertFalse("another editor still renders this side chat", controller.detached)

        sideChats.detach("side-1", secondToken)
        assertTrue(controller.detached)
    }

    fun testClosingSideChatIsSingleFlightAndSurvivesDetach() {
        val token = Any()
        val controller = sideChats.acquire("owner", "side-1", 2, token)

        assertTrue(sideChats.beginClose("side-1"))
        assertTrue(sideChats.isClosing("side-1"))
        assertFalse("a second close must not start another delete", sideChats.beginClose("side-1"))

        sideChats.detach("side-1", token)
        UIUtil.dispatchAllInvocationEvents()

        assertSame(
            "an unloaded controller is kept while close is in flight",
            controller,
            sideChats.controller("side-1"),
        )
        assertTrue(controller.detached)

        sideChats.endClose("side-1")
        assertFalse(sideChats.isClosing("side-1"))
        assertSame(
            "a failed delete reattaches the same controller",
            controller,
            sideChats.acquire("owner", "side-1", 2, Any()),
        )
    }

    fun testDetachEvictsControllerThatNeverLoaded() {
        val token = Any()
        val first = sideChats.acquire("owner", "side-1", 2, token)

        sideChats.detach("side-1", token)
        UIUtil.dispatchAllInvocationEvents()
        assertNull("a never-loaded controller must not stay cached", sideChats.controller("side-1"))
        assertNull("its store goes with it", sideChats.store("side-1"))
        assertNull(sideChats.ownerOf("side-1"))

        val second = sideChats.acquire("owner", "side-1", 2, Any())
        assertNotSame("reopening rebuilds and retries the load", first, second)
    }

    fun testDetachedIdleControllerExpiresAfterIdleTtl() {
        val token = Any()
        val controller = sideChats.acquire("owner", "side-1", 2, token)
        markLoaded(controller)
        sideChats.detach("side-1", token)
        UIUtil.dispatchAllInvocationEvents()
        assertSame(controller, sideChats.controller("side-1"))

        sideChats.prune(System.currentTimeMillis() + 16 * 60 * 1000L)

        assertNull(sideChats.controller("side-1"))
        assertNull(sideChats.store("side-1"))
        assertNull(sideChats.ownerOf("side-1"))
    }

    fun testAcquireAfterDisposeIsRejected() {
        sideChats.dispose()
        var rejected = false
        try {
            sideChats.acquire("owner", "side-1", 2, Any())
        } catch (_: IllegalStateException) {
            rejected = true
        }

        assertTrue("a disposed registry must not create an uncollectable controller", rejected)
    }

    fun testCloseReleasesControllerAndStore() {
        val controller = sideChats.acquire("owner", "side-1", 2, Any())
        markLoaded(controller)
        assertNotNull(sideChats.store("side-1"))

        sideChats.close("side-1")
        UIUtil.dispatchAllInvocationEvents()

        assertNull(sideChats.controller("side-1"))
        assertNull(sideChats.store("side-1"))
        assertNull(sideChats.ownerOf("side-1"))
    }

    fun testMainRegistryDoesNotAdoptSideChatController() {
        val token = Any()
        val side = sideChats.acquire("owner", "side-1", 2, token)
        markLoaded(side)

        val main = registry.acquire("side-1") {
            SessionController("side-1", service, modelStore, null, getProject())
        }

        assertNotSame("side-chat ownership never transfers to the main registry", side, main)
        assertSame(side, sideChats.controller("side-1"))
        assertNotNull(sideChats.store("side-1"))
        sideChats.detach("side-1", token)
        UIUtil.dispatchAllInvocationEvents()
        assertSame(main, registry.find("side-1"))
    }

    fun testOwnerOfReadsExistingPersistedPanelState() {
        val tab = PanelTab("side-tab", PanelTabType.SIDE_CHAT, "Side chat")
        val panel = PanelState(
            opened = true,
            tabs = listOf(tab),
            activeTabId = tab.id,
            tabStates = mapOf(tab.id to PanelTabState(sideChatSessionId = "side-1")),
        )
        getProject().getService(SessionViewStateStore::class.java)
            .save("owner", SessionViewState.initial().copy(panel = panel))

        assertEquals("owner", sideChats.ownerOf("side-1"))
        assertNull(sideChats.ownerOf("unknown"))
    }
}
