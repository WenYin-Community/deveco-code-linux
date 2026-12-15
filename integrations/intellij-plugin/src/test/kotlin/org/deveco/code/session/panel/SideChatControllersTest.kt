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
        val first = sideChats.acquire("owner", "side-1", 2)
        markLoaded(first)
        val store = sideChats.store("side-1")
        assertNotNull(store)

        sideChats.detach("side-1")
        UIUtil.dispatchAllInvocationEvents()
        val second = sideChats.acquire("owner", "side-1", 2)

        assertSame(first, second)
        assertSame("the store survives detach/reattach", store, sideChats.store("side-1"))
        assertEquals("owner", sideChats.ownerOf("side-1"))
    }

    fun testDetachEvictsControllerThatNeverLoaded() {
        val first = sideChats.acquire("owner", "side-1", 2)

        sideChats.detach("side-1")
        UIUtil.dispatchAllInvocationEvents()
        assertNull("a never-loaded controller must not stay cached", sideChats.controller("side-1"))
        assertNull("its store goes with it", sideChats.store("side-1"))
        assertNull(sideChats.ownerOf("side-1"))

        val second = sideChats.acquire("owner", "side-1", 2)
        assertNotSame("reopening rebuilds and retries the load", first, second)
    }

    fun testCloseReleasesControllerAndStore() {
        val controller = sideChats.acquire("owner", "side-1", 2)
        markLoaded(controller)
        assertNotNull(sideChats.store("side-1"))

        sideChats.close("side-1")
        UIUtil.dispatchAllInvocationEvents()

        assertNull(sideChats.controller("side-1"))
        assertNull(sideChats.store("side-1"))
        assertNull(sideChats.ownerOf("side-1"))
    }

    fun testMainRegistryDoesNotAdoptSideChatController() {
        val side = sideChats.acquire("owner", "side-1", 2)
        markLoaded(side)

        val main = registry.acquire("side-1") {
            SessionController("side-1", service, modelStore, null, getProject(), null, null)
        }

        assertNotSame("side-chat ownership never transfers to the main registry", side, main)
        assertSame(side, sideChats.controller("side-1"))
        assertNotNull(sideChats.store("side-1"))
        sideChats.detach("side-1")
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
