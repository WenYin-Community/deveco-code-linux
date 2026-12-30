package org.deveco.code.session

import com.google.gson.Gson
import com.intellij.openapi.project.Project
import org.deveco.code.session.model.QueuedPrompt
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.deveco.code.session.panel.PanelState
import org.deveco.code.session.panel.PanelTab
import org.deveco.code.session.panel.PanelTabState
import org.deveco.code.session.panel.PanelTabType
import org.deveco.code.util.PluginStateFiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Comparator
import java.util.UUID
import java.util.stream.Collectors

class SessionViewStateStoreTest {
    private val projects = mutableListOf<Project>()

    private fun project(locationHash: String): Project {
        val project = Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "locationHash", "getLocationHash" -> locationHash
                "isDisposed" -> false
                else -> null
            }
        } as Project
        projects += project
        return project
    }

    @After
    fun deleteTestProjectState() {
        projects.forEach { project ->
            val root = PluginStateFiles.path(project, "")
            if (!Files.exists(root)) return@forEach
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
        projects.clear()
    }

    private fun location(prefix: String): String = "$prefix-${UUID.randomUUID()}"

    private fun store(locationHash: String) = SessionViewStateStore(project(locationHash))

    private fun state(anchor: String? = null): SessionViewState =
        SessionViewState.initial().copy(anchorMessageId = anchor)

    private fun waitForFlush() {
        Thread.sleep(SessionViewStateLimits.FLUSH_DELAY_MS + 150)
    }

    private fun awaitSessionFile(project: Project, sessionId: String): Path {
        val file = SessionViewStateFiles.sessionFile(project, sessionId)
        val deadline = System.currentTimeMillis() + 10_000
        while (!Files.exists(file) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue("timed out waiting for $file", Files.exists(file))
        return file
    }

    @Test
    fun getReturnsNullForUnknownSession() {
        val locationHash = location("view-state-missing")
        val store = store(locationHash)
        try {
            assertNull(store.get("missing"))
        } finally {
            store.dispose()
        }
    }

    @Test
    fun saveStoresStatePerSession() {
        val locationHash = location("view-state-save")
        val store = store(locationHash)
        try {
            val a = state("a")
            val b = state("b")
            store.save("s1", a)
            store.save("s2", b)
            assertSame(a, store.get("s1"))
            assertSame(b, store.get("s2"))
        } finally {
            store.dispose()
        }
    }

    @Test
    fun configurationSelectionsSurviveStoreReload() {
        val locationHash = location("view-state-configuration")
        val project = project(locationHash)
        val first = SessionViewStateStore(project)
        first.save(
            "s1",
            state("config").copy(
                selectedEffortId = "max",
                permissionModeId = "auto",
            ),
        )
        first.dispose()

        val second = SessionViewStateStore(project)
        try {
            assertEquals("max", second.get("s1")?.selectedEffortId)
            assertEquals("auto", second.get("s1")?.permissionModeId)
        } finally {
            second.dispose()
        }
    }

    @Test
    fun updateTransformsExistingStateAtomically() {
        val locationHash = location("view-state-update")
        val store = store(locationHash)
        try {
            store.save("s1", state("old"))
            store.update("s1") { existing -> existing!!.copy(anchorMessageId = "new") }
            assertEquals("new", store.get("s1")?.anchorMessageId)
        } finally {
            store.dispose()
        }
    }

    @Test
    fun updateCreatesStateWhenAbsent() {
        val locationHash = location("view-state-create")
        val store = store(locationHash)
        try {
            store.update("s1") { existing ->
                assertNull(existing)
                state("from null")
            }
            assertEquals("from null", store.get("s1")?.anchorMessageId)
        } finally {
            store.dispose()
        }
    }

    @Test
    fun updateReturningNullRemovesEntryAndFile() {
        val locationHash = location("view-state-remove-null")
        val project = project(locationHash)
        val store = SessionViewStateStore(project)
        try {
            store.save("s1", state("doomed"))
            val file = awaitSessionFile(project, "s1")
            store.update("s1") { null }
            assertNull(store.get("s1"))
            assertFalse("transform=null deletes synchronously", Files.exists(file))
        } finally {
            store.dispose()
        }
    }

    @Test
    fun removeDeletesStateAndFileAndCancelsDelayedFlush() {
        val locationHash = location("view-state-remove")
        val project = project(locationHash)
        val store = SessionViewStateStore(project)
        try {
            store.save("s1", state("first"))
            val file = awaitSessionFile(project, "s1")
            store.update("s1") { state("second") }
            store.remove("s1")
            assertNull(store.get("s1"))
            assertFalse(Files.exists(file))
            waitForFlush()
            assertFalse("a delayed flush must not recreate a removed file", Files.exists(file))
        } finally {
            store.dispose()
        }
    }

    @Test
    fun removedSessionRejectsLatePersistenceWithoutAffectingOtherSessions() {
        val locationHash = location("view-state-remove-late-save")
        val project = project(locationHash)
        val store = SessionViewStateStore(project)
        try {
            store.save("s1", state("s1"))
            store.save("s2", state("s2"))
            awaitSessionFile(project, "s1")
            val s2File = awaitSessionFile(project, "s2")
            store.remove("s1")

            // SessionFileEditor.dispose() may persist its outgoing view state
            // after the session has already been explicitly deleted.
            store.save("s1", state("late"))

            assertNull(store.get("s1"))
            assertFalse(Files.exists(SessionViewStateFiles.sessionFile(project, "s1")))
            assertNotNull(store.get("s2"))
            assertTrue(Files.exists(s2File))
            val index = SessionViewStateFiles.readIndex(project).index
            assertNotNull(index)
            assertFalse(index!!.sessions.orEmpty().containsKey("s1"))
            assertTrue(index.sessions.orEmpty().containsKey("s2"))

            val reopened = SessionViewStateStore(project)
            try {
                assertNull(reopened.get("s1"))
                assertNotNull(reopened.get("s2"))
            } finally {
                reopened.dispose()
            }
        } finally {
            store.dispose()
        }
    }

    @Test
    fun saveOfEmptyStateDoesNotCreateFileOrIndexEntry() {
        val locationHash = location("view-state-empty")
        val project = project(locationHash)
        val store = SessionViewStateStore(project)
        try {
            store.save("empty", SessionViewState.initial())
            store.dispose()
            assertFalse(Files.exists(SessionViewStateFiles.sessionFile(project, "empty")))
            val index = SessionViewStateFiles.readIndex(project).index
            assertNotNull(index)
            assertFalse(index!!.sessions.orEmpty().containsKey("empty"))
        } finally {
            store.dispose()
        }
    }

    @Test
    fun saveCreatesIndependentHashedFiles() {
        val locationHash = location("view-state-independent")
        val project = project(locationHash)
        val first = SessionViewStateStore(project)
        first.save("A", state("A"))
        first.save("B", state("B"))
        first.dispose()

        val aFile = SessionViewStateFiles.sessionFile(project, "A")
        val bFile = SessionViewStateFiles.sessionFile(project, "B")
        assertTrue(Files.exists(aFile))
        assertTrue(Files.exists(bFile))
        assertEquals(SessionViewStateFiles.sessionFileName("A"), aFile.fileName.toString())
        assertEquals(SessionViewStateFiles.sessionFileName("B"), bFile.fileName.toString())

        val bContent = Files.readString(bFile, StandardCharsets.UTF_8)
        val bTime = FileTime.fromMillis(1_600_000_000_000)
        Files.setLastModifiedTime(bFile, bTime)

        val second = SessionViewStateStore(project)
        try {
            assertEquals("A", second.get("A")?.anchorMessageId)
            second.update("A") { existing -> existing!!.copy(anchorMessageId = "A2") }
        } finally {
            second.dispose()
        }

        assertEquals("A2", SessionViewStateFiles.readSession(project, "A").file?.view?.anchorMessageId)
        assertEquals(bContent, Files.readString(bFile, StandardCharsets.UTF_8))
        assertEquals(bTime, Files.getLastModifiedTime(bFile))
    }

    @Test
    fun getLoadsOnlyRequestedSessionAndIsolatesCorruptSibling() {
        val locationHash = location("view-state-isolated")
        val project = project(locationHash)
        val first = SessionViewStateStore(project)
        first.save("A", state("A"))
        first.save("B", state("B"))
        first.dispose()

        val bFile = SessionViewStateFiles.sessionFile(project, "B")
        Files.writeString(bFile, "{not-json", StandardCharsets.UTF_8)

        val second = SessionViewStateStore(project)
        try {
            assertEquals("A", second.get("A")?.anchorMessageId)
            assertTrue("loading A must not scan B", Files.exists(bFile))
            assertNull(second.get("B"))
            assertFalse("the corrupt file is moved aside", Files.exists(bFile))
            assertTrue(corruptSiblings(project, bFile).isNotEmpty())
            assertNull("a corrupt state is never replaced by an empty one", second.get("B"))
            assertFalse(Files.exists(bFile))
            assertEquals("A", second.get("A")?.anchorMessageId)
        } finally {
            second.dispose()
        }

        val index = SessionViewStateFiles.readIndex(project).index
        assertNotNull(index)
        assertTrue(index!!.sessions.orEmpty().containsKey("A"))
        assertFalse(index.sessions.orEmpty().containsKey("B"))
    }

    @Test
    fun sideChatOwnerSurvivesIndexReloadWithoutReadingSessionFiles() {
        val locationHash = location("view-state-side-owner")
        val project = project(locationHash)
        val first = SessionViewStateStore(project)
        first.save("owner", state("owner").copy(panel = sideChatPanel("side-1")))
        first.dispose()

        val ownerFile = SessionViewStateFiles.sessionFile(project, "owner")
        Files.writeString(ownerFile, "{broken", StandardCharsets.UTF_8)
        val second = SessionViewStateStore(project)
        try {
            assertEquals("owner", second.sideChatOwner("side-1"))
            assertNull(second.get("owner"))
            assertNull("quarantine removes the corrupt owner mapping", second.sideChatOwner("side-1"))
        } finally {
            second.dispose()
        }
    }

    @Test
    fun lruEvictsCleanEntriesAndReloadsFromDisk() {
        val locationHash = location("view-state-lru")
        val store = store(locationHash)
        try {
            store.update("A") {
                SessionViewState.initial().copy(
                    anchorMessageId = "A",
                    queuedPrompts = listOf(QueuedPrompt("queue-1", "only in memory")),
                )
            }
            repeat(SessionViewStateLimits.MAX_CACHED_STATES) { index ->
                store.save("B$index", state("B$index"))
            }

            val restored = store.get("A")
            assertNotNull(restored)
            assertEquals("A", restored!!.anchorMessageId)
            assertTrue("evicted state reloads from disk without process-only fields", restored.queuedPrompts.isEmpty())
        } finally {
            store.dispose()
        }
    }

    @Test
    fun onlyPersistedFieldChangesRewriteSessionFile() {
        val locationHash = location("view-state-noop")
        val project = project(locationHash)
        val store = SessionViewStateStore(project)
        try {
            store.save("A", state("A"))
            val file = awaitSessionFile(project, "A")
            val content = Files.readString(file, StandardCharsets.UTF_8)
            val fixed = FileTime.fromMillis(1_650_000_000_000)
            Files.setLastModifiedTime(file, fixed)

            store.update("A") { existing ->
                existing!!.copy(queuedPrompts = listOf(QueuedPrompt("queue-1", "memory only")))
            }
            waitForFlush()

            assertEquals(content, Files.readString(file, StandardCharsets.UTF_8))
            assertEquals(fixed, Files.getLastModifiedTime(file))
        } finally {
            store.dispose()
        }
    }

    @Test
    fun viewedTurnsAreTruncatedAndDefaultPanelIsOmitted() {
        val locationHash = location("view-state-caps")
        val project = project(locationHash)
        val store = SessionViewStateStore(project)
        try {
            store.save(
                "A",
                SessionViewState.initial().copy(
                    anchorMessageId = "A",
                    panel = PanelState(),
                    textFollowsContext = true,
                    viewedTurnIds = (0 until 600).mapTo(LinkedHashSet()) { "turn-$it" },
                ),
            )
            store.dispose()

            val raw = Gson().fromJson(
                Files.readString(SessionViewStateFiles.sessionFile(project, "A"), StandardCharsets.UTF_8),
                SessionViewFile::class.java,
            )
            val view = raw.view!!
            assertEquals(SessionViewStateLimits.MAX_VIEWED_TURNS, view.viewedTurnIds!!.size)
            assertEquals("turn-100", view.viewedTurnIds!!.first())
            assertNull(view.panel)
            assertEquals(true, view.textFollowsContext)

            val restored = SessionViewStateStore(project).use { reopened ->
                reopened.get("A")!!
            }
            assertNull(restored.panel)
            assertTrue(restored.textFollowsContext)
        } finally {
            store.dispose()
        }
    }

    @Test
    fun missingIndexRecoversByNameHashWithoutScanningOtherFiles() {
        val locationHash = location("view-state-index-recovery")
        val project = project(locationHash)
        SessionViewStateFiles.writeSession(
            project,
            "A",
            System.currentTimeMillis(),
            PersistedView(anchorMessageId = "A"),
        )

        val store = SessionViewStateStore(project)
        try {
            assertEquals("A", store.get("A")?.anchorMessageId)
        } finally {
            store.dispose()
        }
        val index = SessionViewStateFiles.readIndex(project).index
        assertNotNull(index)
        assertTrue(index!!.sessions.orEmpty().containsKey("A"))
    }

    @Test
    fun capacityPrunesOldestSessionWithoutUserInput() {
        val locationHash = location("view-state-prune-count")
        val project = project(locationHash)
        seedSessions(
            project,
            count = SessionViewStateLimits.MAX_SESSION_FILES + 1,
        ) { index, _ -> PersistedView(anchorMessageId = "anchor-$index") }

        val store = SessionViewStateStore(project)
        store.dispose()

        assertFalse(Files.exists(SessionViewStateFiles.sessionFile(project, "s0")))
        assertTrue(Files.exists(SessionViewStateFiles.sessionFile(project, "s1")))
        val index = SessionViewStateFiles.readIndex(project).index!!
        assertEquals(SessionViewStateLimits.MAX_SESSION_FILES, index.sessions.orEmpty().size)
        assertFalse(index.sessions.orEmpty().containsKey("s0"))
    }

    @Test
    fun capacityProtectsEveryEntryWithUserInput() {
        val locationHash = location("view-state-prune-protected")
        val project = project(locationHash)
        seedSessions(
            project,
            count = SessionViewStateLimits.MAX_SESSION_FILES + 1,
        ) { index, _ -> PersistedView(draft = "keep-$index") }

        val store = SessionViewStateStore(project)
        store.dispose()

        repeat(SessionViewStateLimits.MAX_SESSION_FILES + 1) { index ->
            assertTrue(Files.exists(SessionViewStateFiles.sessionFile(project, "s$index")))
        }
        val index = SessionViewStateFiles.readIndex(project).index!!
        assertEquals(SessionViewStateLimits.MAX_SESSION_FILES + 1, index.sessions.orEmpty().size)
    }

    @Test
    fun capacityPrunesByTotalBytesAndLastAccess() {
        val locationHash = location("view-state-prune-bytes")
        val project = project(locationHash)
        val large = "x".repeat(4_500_000)
        val entries = linkedMapOf(
            "old" to IndexedSession(
                file = SessionViewStateFiles.sessionFileName("old"),
                lastAccessedAt = 1,
                hasUserInput = false,
            ),
            "new" to IndexedSession(
                file = SessionViewStateFiles.sessionFileName("new"),
                lastAccessedAt = 2,
                hasUserInput = false,
            ),
        )
        SessionViewStateFiles.writeSession(
            project,
            "old",
            System.currentTimeMillis(),
            PersistedView(anchorMessageId = "old", findQuery = large),
        )
        SessionViewStateFiles.writeSession(
            project,
            "new",
            System.currentTimeMillis(),
            PersistedView(anchorMessageId = "new", findQuery = large),
        )
        SessionViewStateFiles.writeIndex(
            project,
            SessionViewIndex(
                schemaVersion = SessionViewStateFiles.SCHEMA_VERSION,
                sessions = entries,
                sideChatOwners = LinkedHashMap(),
            ),
        )

        val store = SessionViewStateStore(project)
        store.dispose()

        assertFalse(Files.exists(SessionViewStateFiles.sessionFile(project, "old")))
        assertTrue(Files.exists(SessionViewStateFiles.sessionFile(project, "new")))
    }

    @Test
    fun sha256FileNameUsesUtf8AndLowercaseHex() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad.json",
            SessionViewStateFiles.sessionFileName("abc"),
        )
        val expected = MessageDigest.getInstance("SHA-256")
            .digest("会话-1".toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            } + ".json"
        assertEquals(expected, SessionViewStateFiles.sessionFileName("会话-1"))
    }

    @Test
    fun persistedViewRestoresAcrossStoreInstances() {
        val locationHash = location("view-state-persist")
        val reference = PromptPart.ResourceLink(
            uri = pathToPromptUri("src/Main.ets", 10..20),
            name = "Main.ets",
        )
        val image = PromptPart.Image(
            path = Path.of("tmp", "shot.png").toAbsolutePath().normalize().toString(),
            name = "shot.png",
            mimeType = "image/png",
        )
        val saved = SessionViewState.initial().copy(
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

        val restored = store(locationHash).use { it.get("s1")!! }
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
    fun persistedPanelRestoresAcrossStoreInstances() {
        val locationHash = location("view-state-panel")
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

        assertEquals(panel, store(locationHash).use { it.get("s1")?.panel })
    }

    @Test
    fun collapsedPanelKeepsTabsAcrossStoreInstances() {
        val locationHash = location("view-state-collapsed")
        val panel = PanelState(
            opened = false,
            tabs = listOf(PanelTab("terminal", PanelTabType.TERMINAL, "Terminal")),
            activeTabId = "terminal",
        )
        val first = store(locationHash)
        first.save("s1", state().copy(panel = panel))
        first.dispose()

        assertEquals(panel, store(locationHash).use { it.get("s1")?.panel })
    }

    private fun sideChatPanel(sideChatId: String): PanelState {
        val tab = PanelTab("side-tab", PanelTabType.SIDE_CHAT, "Side chat")
        return PanelState(
            tabs = listOf(tab),
            activeTabId = tab.id,
            tabStates = mapOf(tab.id to PanelTabState(sideChatSessionId = sideChatId)),
        )
    }

    private fun corruptSiblings(project: Project, file: Path): List<Path> =
        Files.list(SessionViewStateFiles.sessionsDir(project)).use { stream ->
            stream.filter { it.fileName.toString().startsWith("${file.fileName}.corrupt-") }
                .collect(Collectors.toList())
        }

    private fun seedSessions(project: Project, count: Int, view: (Int, Long) -> PersistedView) {
        val entries = LinkedHashMap<String, IndexedSession>()
        repeat(count) { index ->
            val sessionId = "s$index"
            val accessedAt = index.toLong()
            val persisted = view(index, accessedAt)
            SessionViewStateFiles.writeSession(
                project,
                sessionId,
                System.currentTimeMillis(),
                persisted,
            )
            entries[sessionId] = IndexedSession(
                file = SessionViewStateFiles.sessionFileName(sessionId),
                lastAccessedAt = accessedAt,
                hasUserInput = persisted.hasUserInput(),
            )
        }
        SessionViewStateFiles.writeIndex(
            project,
            SessionViewIndex(
                schemaVersion = SessionViewStateFiles.SCHEMA_VERSION,
                sessions = entries,
                sideChatOwners = LinkedHashMap(),
            ),
        )
    }

    private inline fun <T> SessionViewStateStore.use(block: (SessionViewStateStore) -> T): T {
        try {
            return block(this)
        } finally {
            dispose()
        }
    }
}
