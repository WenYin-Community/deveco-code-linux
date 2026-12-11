package org.deveco.code.session

import com.intellij.openapi.project.Project
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.deveco.code.session.panel.PanelState
import org.deveco.code.session.panel.PanelTab
import org.deveco.code.session.panel.PanelTabState
import org.deveco.code.session.panel.PanelTabType
import org.deveco.code.util.PluginStateFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.file.Files

class SessionViewStateStoreTest {
    private var projectSequence = 0

    private fun project(locationHash: String = "view-state-test-${projectSequence++}"): Project =
        Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { _, method, _ ->
            if (method.name == "locationHash" || method.name == "getLocationHash") locationHash else null
        } as Project

    private fun store(locationHash: String = "view-state-test-${projectSequence++}") =
        SessionViewStateStore(project(locationHash))

    private fun state(anchor: String? = null): SessionViewState = SessionViewState(
        anchorMessageId = anchor,
        firstVisibleItemIndex = 0,
        firstVisibleItemOffset = 0,
        followTail = true,
        expandedThoughts = emptyMap(),
        expandedTools = emptyMap(),
        previewFilePath = null,
        previewLine = null,
        previewOffset = null,
        previewLimit = null,
        previewProportion = 0f,
    )

    @Test
    fun getReturnsNullForUnknownSession() {
        assertNull(store().get("missing"))
    }

    @Test
    fun saveStoresStatePerSession() {
        val store = store()
        val a = state("a")
        val b = state("b")
        store.save("s1", a)
        store.save("s2", b)
        assertSame(a, store.get("s1"))
        assertSame(b, store.get("s2"))
    }

    @Test
    fun updateTransformsExistingStateAtomically() {
        val store = store()
        store.save("s1", state("old"))
        store.update("s1") { existing -> existing!!.copy(anchorMessageId = "new") }
        assertEquals("new", store.get("s1")?.anchorMessageId)
    }

    @Test
    fun updateCreatesStateWhenAbsent() {
        val store = store()
        store.update("s1") { existing ->
            assertNull(existing)
            state("from null")
        }
        assertEquals("from null", store.get("s1")?.anchorMessageId)
    }

    @Test
    fun updateReturningNullRemovesEntry() {
        val store = store()
        store.save("s1", state("doomed"))
        store.update("s1") { null }
        assertNull(store.get("s1"))
    }

    @Test
    fun removeClearsState() {
        val store = store()
        store.save("s1", state("anchor"))
        store.remove("s1")
        assertNull(store.get("s1"))
    }

    @Test
    fun persistedViewStateRestoresAcrossStoreInstances() {
        val locationHash = "view-state-persist-${projectSequence++}"
        val reference = PromptPart.ResourceLink(
            uri = pathToPromptUri("src/Main.ets", 10..20),
            name = "Main.ets",
        )
        val image = PromptPart.Image(
            path = "C:\\tmp\\shot.png",
            name = "shot.png",
            mimeType = "image/png",
        )
        val saved = state("draft").copy(
            anchorMessageId = "m42",
            firstVisibleItemIndex = 3,
            firstVisibleItemOffset = 17,
            followTail = false,
            expandedThoughts = mapOf("thought-1" to true),
            expandedTools = mapOf("tool-1" to true),
            previewFilePath = "src/Preview.ets",
            previewLine = 7,
            previewOffset = 2,
            previewLimit = 120,
            previewProportion = 0.45f,
            draft = "draft",
            promptParts = listOf(reference, image),
            textFollowsContext = true,
            promptBookmarks = setOf("prompt-1"),
            viewedTurnIds = setOf("prompt-2"),
            findQuery = "needle",
        )
        val first = store(locationHash)
        first.save("s1", saved)
        first.dispose()

        val restored = store(locationHash).get("s1")!!
        assertEquals("draft", restored.draft)
        assertEquals("m42", restored.anchorMessageId)
        assertEquals(3, restored.firstVisibleItemIndex)
        assertEquals(17, restored.firstVisibleItemOffset)
        assertEquals(false, restored.followTail)
        assertEquals(mapOf("thought-1" to true), restored.expandedThoughts)
        assertEquals(mapOf("tool-1" to true), restored.expandedTools)
        assertEquals("src/Preview.ets", restored.previewFilePath)
        assertEquals(7, restored.previewLine)
        assertEquals(2, restored.previewOffset)
        assertEquals(120, restored.previewLimit)
        assertEquals(0.45f, restored.previewProportion)
        assertEquals(listOf(reference, image), restored.promptParts)
        assertTrue(restored.textFollowsContext)
        assertEquals(setOf("prompt-1"), restored.promptBookmarks)
        assertEquals(setOf("prompt-2"), restored.viewedTurnIds)
        assertEquals("needle", restored.findQuery)
    }

    @Test
    fun legacyFileWithoutNewFieldsLoadsAsInitialState() {
        val project = project("view-state-legacy-${projectSequence++}")
        val file = PluginStateFiles.path(project, "session-view-state.json")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """{"sessions":{"old":{"promptBookmarks":["bookmark"],"viewedTurnIds":[],"findQuery":""}}}""",
        )

        val restored = SessionViewStateStore(project).get("old")!!
        assertEquals("", restored.draft)
        assertNull(restored.anchorMessageId)
        assertEquals(0, restored.firstVisibleItemIndex)
        assertEquals(true, restored.followTail)
        assertTrue(restored.expandedThoughts.isEmpty())
        assertTrue(restored.promptParts.isEmpty())
        assertEquals(setOf("bookmark"), restored.promptBookmarks)
        assertNull(restored.panel)
    }

    @Test
    fun persistedPanelRestoresAcrossStoreInstances() {
        val locationHash = "view-state-panel-${projectSequence++}"
        val panel = PanelState(
            opened = true,
            tabs = listOf(
                PanelTab("terminal", PanelTabType.TERMINAL, "Terminal"),
                PanelTab("files", PanelTabType.PROJECT_FILES, "Files"),
                PanelTab("artifacts", PanelTabType.ARTIFACTS, "Artifacts"),
            ),
            activeTabId = "files",
            proportion = 0.45f,
            fullscreen = true,
            tabStates = mapOf(
                "files" to PanelTabState(selectedPath = "src/Main.ets", listFilter = "main"),
                "artifacts" to PanelTabState(previewPath = "build/app.hap"),
            ),
        )
        val first = store(locationHash)
        first.save("s1", state().copy(panel = panel))
        first.dispose()

        val restored = store(locationHash).get("s1")!!
        assertEquals(panel, restored.panel)
    }

    @Test
    fun sideChatOwnerRestoresFromPersistedPanel() {
        val locationHash = "view-state-side-chat-owner-${projectSequence++}"
        val tab = PanelTab("side-tab", PanelTabType.SIDE_CHAT, "Side chat")
        val panel = PanelState(
            tabs = listOf(tab),
            activeTabId = tab.id,
            tabStates = mapOf(tab.id to PanelTabState(sideChatSessionId = "side-1")),
        )
        val first = store(locationHash)
        first.save("owner", state().copy(panel = panel))
        first.dispose()

        val restored = store(locationHash)
        assertEquals("owner", restored.sideChatOwner("side-1"))
        assertNull(restored.sideChatOwner("unknown"))
    }

    @Test
    fun collapsedPanelKeepsTabsAcrossStoreInstances() {
        val locationHash = "view-state-collapsed-panel-${projectSequence++}"
        val panel = PanelState(
            opened = false,
            tabs = listOf(PanelTab("terminal", PanelTabType.TERMINAL, "Terminal")),
            activeTabId = "terminal",
        )
        val first = store(locationHash)
        first.save("s1", state().copy(panel = panel))
        first.dispose()

        assertEquals(panel, store(locationHash).get("s1")?.panel)
    }
}
