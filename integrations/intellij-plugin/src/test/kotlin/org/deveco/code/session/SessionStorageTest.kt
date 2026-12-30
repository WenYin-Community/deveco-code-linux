package org.deveco.code.session

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionInfo
import com.intellij.testFramework.LightPlatformTestCase
import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.panel.ChangeEvidence
import org.deveco.code.session.panel.ChangeEvidenceBasis
import org.deveco.code.session.panel.ChangeEvidenceConfidence
import org.deveco.code.session.panel.ChangeEvidenceSource
import org.deveco.code.session.panel.ChangeStatus
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.panel.allowsEvidenceBasedRevert
import org.deveco.code.session.replay.ConversationReplay
import org.deveco.code.util.PluginStateFiles
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

/**
 * Platform-fixture unit tests for [SessionStorage]: the properties-backed
 * persistence layer for session flags, titles, pinned/archive records,
 * durations, per-message attachments / file refs / original texts and the
 * delete-local-session cleanup. State files are wiped per
 * test for isolation.
 */
@OptIn(UnstableApi::class)
class SessionStorageTest : LightPlatformTestCase() {

    private lateinit var viewStateStore: SessionViewStateStore

    override fun setUp() {
        super.setUp()
        Files.deleteIfExists(PluginStateFiles.path(getProject(), "sessions.properties"))
        Files.deleteIfExists(PluginStateFiles.path(getProject(), "durations.properties"))
        Files.deleteIfExists(PluginStateFiles.path(getProject(), "turn-changes-s1.json"))
        deleteViewStateDirectory()
        (getProject() as com.intellij.serviceContainer.ComponentManagerImpl).replaceServiceInstance(
            SessionViewStateStore::class.java,
            SessionViewStateStore(getProject()).also { viewStateStore = it },
            testRootDisposable,
        )
    }

    private fun project() = getProject()

    private fun deleteViewStateDirectory() {
        val root = PluginStateFiles.path(getProject(), "session-view-state")
        if (!Files.exists(root)) return
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    private fun sessionInfo(id: String, title: String? = "Title $id", updatedAt: String? = "2026-11-11T10:00:00Z") =
        SessionInfo(SessionId(id), "/work/dir", title, updatedAt)

    // --- Last active ---

    fun testLastActiveSessionIdRoundTrip() {
        assertNull(SessionStorage.lastActiveSessionId(project()))

        SessionStorage.setLastActiveSessionId(project(), "s1")
        assertEquals("s1", SessionStorage.lastActiveSessionId(project()))

        SessionStorage.setLastActiveSessionId(project(), null)
        assertNull(SessionStorage.lastActiveSessionId(project()))

        SessionStorage.setLastActiveSessionId(project(), "")
        assertNull(SessionStorage.lastActiveSessionId(project()))
    }

    // --- Recent sort preferences ---

    fun testRecentSortModeAndOrderRoundTrip() {
        assertEquals(SessionSortMode.RECENT, SessionStorage.recentSortMode(project()))
        assertTrue(SessionStorage.recentOrder(project()).isEmpty())

        SessionStorage.setRecentSortMode(project(), SessionSortMode.MANUAL)
        SessionStorage.setRecentOrder(project(), listOf("s2", "s1", "s2", " "))

        assertEquals(SessionSortMode.MANUAL, SessionStorage.recentSortMode(project()))
        assertEquals(listOf("s2", "s1"), SessionStorage.recentOrder(project()))

        SessionStorage.setRecentSortMode(project(), SessionSortMode.RECENT)
        assertEquals(SessionSortMode.RECENT, SessionStorage.recentSortMode(project()))
    }

    fun testPinnedSortModeAndOrderRoundTrip() {
        assertEquals(SessionSortMode.RECENT, SessionStorage.pinnedSortMode(project()))
        assertTrue(SessionStorage.pinnedOrder(project()).isEmpty())

        SessionStorage.setPinnedSortMode(project(), SessionSortMode.MANUAL)
        SessionStorage.setPinnedOrder(project(), listOf("s3", "s1", "s3", " "))

        assertEquals(SessionSortMode.MANUAL, SessionStorage.pinnedSortMode(project()))
        assertEquals(listOf("s3", "s1"), SessionStorage.pinnedOrder(project()))
    }

    // --- Pinned / archive ---

    fun testTogglePinnedAddsThenRemoves() {
        SessionStorage.togglePinned(project(), sessionInfo("s1"))
        assertEquals(setOf("s1"), SessionStorage.pinnedIds(project()))

        SessionStorage.togglePinned(project(), sessionInfo("s1"))
        assertTrue(SessionStorage.pinnedIds(project()).isEmpty())
    }

    fun testTogglePinnedWithExplicitFlag() {
        SessionStorage.togglePinned(project(), sessionInfo("s1"), pinned = true)
        SessionStorage.togglePinned(project(), sessionInfo("s1"), pinned = true)
        assertEquals(setOf("s1"), SessionStorage.pinnedIds(project()))

        SessionStorage.togglePinned(project(), sessionInfo("s1"), pinned = false)
        assertTrue(SessionStorage.pinnedIds(project()).isEmpty())
    }

    fun testRemovePinnedOnMissingSessionIsNoop() {
        SessionStorage.removePinned(project(), "missing")
        assertTrue(SessionStorage.pinnedIds(project()).isEmpty())
    }

    fun testLegacyFavoriteStorageReadsAsPinned() {
        val properties = java.util.Properties().apply {
            setProperty("deveco.sessions.favorites", "s1\tTitle s1\t2026-11-11T10:00:00Z\t")
        }
        PluginStateFiles.writeProperties(project(), "sessions.properties", properties)

        assertEquals(setOf("s1"), SessionStorage.pinnedIds(project()))
    }

    fun testPinnedStateWritesLegacyFavoriteKey() {
        SessionStorage.togglePinned(project(), sessionInfo("s1"), pinned = true)
        assertNotNull(
            PluginStateFiles.readProperties(project(), "sessions.properties")
                .getProperty("deveco.sessions.favorites"),
        )

        SessionStorage.togglePinned(project(), sessionInfo("s1"), pinned = false)
        assertNull(
            PluginStateFiles.readProperties(project(), "sessions.properties")
                .getProperty("deveco.sessions.favorites"),
        )
    }

    fun testArchiveRecordsTimestampAndMetadata() {
        SessionStorage.archive(project(), sessionInfo("s1"))

        assertEquals(setOf("s1"), SessionStorage.archivedIds(project()))
        val record = SessionStorage.archived(project())["s1"]
        assertNotNull(record)
        assertEquals("s1", record!!.sessionId)
        assertEquals("Title s1", record.title)
        assertEquals("2026-11-11T10:00:00Z", record.updatedAt)
        assertNotNull(record.archivedAt)

        SessionStorage.unarchive(project(), "s1")
        assertTrue(SessionStorage.archivedIds(project()).isEmpty())
    }

    // --- Custom titles ---

    fun testCustomTitleRoundTripAndBlankRemoval() {
        SessionStorage.setCustomTitle(project(), "s1", "My session")
        assertEquals("My session", SessionStorage.customTitle(project(), "s1"))

        SessionStorage.setCustomTitle(project(), "s1", "   ")
        assertNull(SessionStorage.customTitle(project(), "s1"))
    }

    fun testCustomTitleSanitizesTabsAndNewlines() {
        SessionStorage.setCustomTitle(project(), "s1", "a\tb\nc")

        assertEquals("a b c", SessionStorage.customTitle(project(), "s1"))
    }

    fun testCustomTitlesMapAndRemove() {
        SessionStorage.setCustomTitle(project(), "s1", "One")
        SessionStorage.setCustomTitle(project(), "s2", "Two")

        assertEquals(mapOf("s1" to "One", "s2" to "Two"), SessionStorage.customTitles(project()))

        SessionStorage.removeCustomTitle(project(), "s1")
        assertEquals(mapOf("s2" to "Two"), SessionStorage.customTitles(project()))
    }

    // --- New / interacted flags ---

    fun testNewSessionIdsAddAndRemove() {
        SessionStorage.addNewSession(project(), "s1")
        SessionStorage.addNewSession(project(), "s2")
        SessionStorage.addNewSession(project(), "s1")

        assertEquals(setOf("s1", "s2"), SessionStorage.newSessionIds(project()))

        SessionStorage.removeNewSession(project(), "s1")
        assertEquals(setOf("s2"), SessionStorage.newSessionIds(project()))
    }

    fun testMarkInteractedAddsToInteractedAndClearsNewFlag() {
        SessionStorage.addNewSession(project(), "s1")

        SessionStorage.markInteracted(project(), "s1")

        assertEquals(setOf("s1"), SessionStorage.interactedIds(project()))
        assertTrue(SessionStorage.newSessionIds(project()).isEmpty())
    }

    fun testMarkInteractedBatchAndPrune() {
        SessionStorage.markInteractedBatch(project(), setOf("s1", "s2"))

        assertEquals(setOf("s1", "s2"), SessionStorage.interactedIds(project()))

        SessionStorage.pruneInteractedIds(project(), setOf("s1"))
        assertEquals(setOf("s1"), SessionStorage.interactedIds(project()))
    }

    fun testRebuildNewSessionIdsKeepsUnreportedAndAddsLive() {
        SessionStorage.addNewSession(project(), "not-in-backend")

        SessionStorage.rebuildNewSessionIds(project(), liveIds = setOf("live-1"))

        assertEquals(setOf("not-in-backend", "live-1"), SessionStorage.newSessionIds(project()))
    }

    // --- Abnormal / unread ---

    fun testAbnormalIdsLifecycle() {
        SessionStorage.markAbnormal(project(), "s1")
        assertEquals(setOf("s1"), SessionStorage.abnormalIds(project()))

        SessionStorage.clearAbnormal(project(), "s1")
        assertTrue(SessionStorage.abnormalIds(project()).isEmpty())

        SessionStorage.markAbnormal(project(), "s1")
        SessionStorage.markAbnormal(project(), "s2")
        SessionStorage.pruneAbnormalIds(project(), setOf("s1"))
        assertEquals(setOf("s1"), SessionStorage.abnormalIds(project()))
    }

    fun testUnreadIdsLifecycle() {
        SessionStorage.markUnread(project(), "s1")
        SessionStorage.markUnread(project(), "s2")
        assertEquals(setOf("s1", "s2"), SessionStorage.unreadIds(project()))

        SessionStorage.markRead(project(), "s1")
        assertEquals(setOf("s2"), SessionStorage.unreadIds(project()))

        SessionStorage.pruneUnreadIds(project(), emptySet())
        assertTrue(SessionStorage.unreadIds(project()).isEmpty())
    }

    // --- Durations ---

    fun testDurationsRoundTripAndRemoval() {
        SessionStorage.saveLastDuration(project(), "s1", 5L)
        SessionStorage.saveLastDuration(project(), "s2", 7L)

        assertEquals(mapOf("s1" to 5L, "s2" to 7L), SessionStorage.loadLastDurations(project()))

        SessionStorage.removeLastDuration(project(), "s1")
        assertEquals(mapOf("s2" to 7L), SessionStorage.loadLastDurations(project()))
    }

    // --- Attachments / file refs / original texts ---

    private fun tempFile(): java.io.File = java.nio.file.Files.createTempFile("attachment", ".txt").toFile()

    private fun attachment(name: String, path: String): PromptPart.ResourceLink = PromptPart.ResourceLink(
        uri = pathToPromptUri(path),
        name = name,
    )

    fun testAttachmentsRoundTripWithEscaping() {
        val escapedName = if (java.io.File.separatorChar == '/') "x|y%z.txt" else "x%y%z.txt"
        val escapedPath =
            java.io.File(java.nio.file.Files.createTempDirectory("attachment%dir").toFile(), escapedName).path
        val items = listOf(attachment("a|b%2", escapedPath), attachment("plain.txt", tempFile().path))

        SessionStorage.saveAttachments(project(), "s1", mapOf(0 to items.subList(0, 1), 2 to items.subList(1, 2)))

        assertEquals(
            mapOf(0 to listOf(items[0]), 2 to listOf(items[1])),
            SessionStorage.loadAttachmentsByIndex(project(), "s1"),
        )
    }

    fun testSaveAttachmentsWithEmptyMapClears() {
        SessionStorage.saveAttachments(
            project(),
            "s1",
            mapOf(0 to listOf(attachment("a", tempFile().path))),
        )
        SessionStorage.saveAttachments(project(), "s1", emptyMap())

        assertTrue(SessionStorage.loadAttachmentsByIndex(project(), "s1").isEmpty())
    }

    fun testFileRefsRoundTripAndRemoval() {
        val refs = listOf(
            FileReference("/src/a b.txt", 1, 5, "selected\n文本|with pipe"),
            FileReference("/src/a b.txt", 10, 20),
        )

        SessionStorage.saveFileRefs(project(), "s1", mapOf(0 to refs))
        assertEquals(mapOf(0 to refs), SessionStorage.loadFileRefsByIndex(project(), "s1"))

        SessionStorage.removeFileRefs(project(), "s1")
        assertTrue(SessionStorage.loadFileRefsByIndex(project(), "s1").isEmpty())
    }

    fun testPromptArtifactsPersistAndDiscardByOrdinal() {
        val attachments = listOf(attachment("a.txt", tempFile().path))
        val refs = listOf(FileReference("/src/a.txt", 1, 5, "selected"))
        SessionStorage.setBackendUserMsgCount(project(), "s1", 0)

        SessionStorage.persistPromptArtifacts(
            project = project(),
            sessionId = "s1",
            userMsgIndex = 0,
            originalText = "/skill typed",
            promptText = "expanded template",
            attachments = attachments,
            fileReferences = refs,
            replayableSlashText = true,
        )

        assertEquals(mapOf(0 to attachments), SessionStorage.loadAttachmentsByIndex(project(), "s1"))
        assertEquals(mapOf(0 to refs), SessionStorage.loadFileRefsByIndex(project(), "s1"))
        assertEquals(mapOf(0 to "/skill typed"), SessionStorage.loadOriginalTexts(project(), "s1"))

        SessionStorage.discardPromptArtifacts(project(), "s1", 0)

        assertTrue(SessionStorage.loadAttachmentsByIndex(project(), "s1").isEmpty())
        assertTrue(SessionStorage.loadFileRefsByIndex(project(), "s1").isEmpty())
        assertTrue(SessionStorage.loadOriginalTexts(project(), "s1").isEmpty())
    }

    fun testDecorationOrdinalAdvancesAfterEachBackendUser() {
        val refs = mutableMapOf(0 to listOf(FileReference("/tmp/one.kt", 1, 5)))
        assertEquals(0, SessionStorage.getBackendUserMsgCount(project(), "s1"))
        SessionStorage.saveFileRefs(
            project(),
            "s1",
            refs,
        )
        SessionStorage.setBackendUserMsgCount(project(), "s1", 1)

        val next = SessionStorage.getBackendUserMsgCount(project(), "s1")
        refs[next] = listOf(FileReference("/tmp/two.kt", 2, 3))
        SessionStorage.saveFileRefs(
            project(),
            "s1",
            refs,
        )

        assertEquals(setOf(0, 1), SessionStorage.loadFileRefsByIndex(project(), "s1").keys)
    }

    fun testLegacyDetectionAndNewSessionReplayStaysEmpty() {
        assertFalse(SessionStorage.isLegacyConversation(project(), "new-session"))
        val replay = ConversationReplay()
        replay.reset(project(), "new-session")

        assertTrue(replay.originalTexts.isEmpty())
        assertTrue(replay.fileReferences.isEmpty())
        assertTrue(replay.attachments.isEmpty())
        assertTrue(replay.interruptedIndices.isEmpty())
        assertFalse(SessionStorage.isLegacyConversation(project(), "new-session"))
    }

    fun testLegacySessionReplayLoadsOrdinalDecorations() {
        SessionStorage.saveFileRefs(
            project(),
            "legacy-session",
            mapOf(0 to listOf(FileReference("/tmp/legacy.kt", 1, 5, "selected"))),
        )
        assertTrue(SessionStorage.isLegacyConversation(project(), "legacy-session"))

        val replay = ConversationReplay()
        replay.reset(project(), "legacy-session")

        assertEquals("selected", replay.fileReferences.getValue(0).single().selectedText)
    }

    fun testFourFieldFileRefsRemainReadable() {
        val props = PluginStateFiles.readProperties(project(), "sessions.properties")
        props.setProperty("deveco.sessions.filerefs.legacy4", "0|/tmp/legacy4.kt|1|5")
        PluginStateFiles.writeProperties(project(), "sessions.properties", props)

        assertEquals(
            listOf(FileReference("/tmp/legacy4.kt", 1, 5)),
            SessionStorage.loadFileRefsByIndex(project(), "legacy4")[0],
        )
    }

    fun testOriginalTextsRoundTripWithEscapes() {
        val texts = mapOf(0 to "line1\nline2", 1 to "back\\slash and |pipe| and\ttab")

        SessionStorage.saveOriginalTexts(project(), "s1", texts)

        assertEquals(texts, SessionStorage.loadOriginalTexts(project(), "s1"))

        SessionStorage.removeOriginalTexts(project(), "s1")
        assertTrue(SessionStorage.loadOriginalTexts(project(), "s1").isEmpty())
    }

    // --- Backend message counter / interrupted indices ---

    fun testBackendUserMsgCount() {
        assertEquals(0, SessionStorage.getBackendUserMsgCount(project(), "s1"))

        SessionStorage.setBackendUserMsgCount(project(), "s1", 3)
        assertEquals(3, SessionStorage.getBackendUserMsgCount(project(), "s1"))
    }

    fun testInterruptedIndicesRoundTripAndClear() {
        SessionStorage.saveInterruptedIndices(project(), "s1", setOf(1, 3, 5))
        assertEquals(setOf(1, 3, 5), SessionStorage.loadInterruptedIndices(project(), "s1"))

        SessionStorage.saveInterruptedIndices(project(), "s1", emptySet())
        assertTrue(SessionStorage.loadInterruptedIndices(project(), "s1").isEmpty())
    }

    // --- Turn change cards ---

    fun testUndoneTurnChangesKeepTheirCardSnapshot() {
        val change = ChangeEntry(
            path = "note.md",
            status = ChangeStatus.MODIFIED,
            additions = 1,
            deletions = 0,
            beforeText = "b8t\n",
            afterText = "b8t\n111\n",
            hasFullSnapshot = true,
        )

        SessionStorage.saveTurnChanges(
            project(),
            "s1",
            mapOf(1 to TurnChangeSnapshot(listOf(change), fromTools = true, undone = true)),
        )

        val loaded = SessionStorage.loadTurnChanges(project(), "s1").getValue(1)
        assertTrue(loaded.undone)
        assertEquals(listOf(change), loaded.changes)
    }

    fun testLegacyTurnChangeWithoutCountsLoadsAsUnknown() {
        val file = PluginStateFiles.path(project(), "turn-changes-s1.json")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """
            [{"ordinal":0,"changes":[{"path":"note.md","status":"MODIFIED","hasFullSnapshot":false}]}]
            """.trimIndent(),
        )

        val change = SessionStorage.loadTurnChanges(project(), "s1").getValue(0).changes.single()

        assertEquals(-1, change.additions)
        assertEquals(-1, change.deletions)
    }

    fun testTurnChangeEvidenceRoundTripsWithoutChangingLegacyDefaults() {
        val evidence = listOf(
            ChangeEvidence(
                source = ChangeEvidenceSource.PATH_PROBE,
                confidence = ChangeEvidenceConfidence.TURN_SCOPED,
                basis = ChangeEvidenceBasis.COMMAND_PATH,
                callId = "call-1",
                turnId = "turn-1",
            ),
        )
        val change = ChangeEntry(
            path = "note.md",
            status = ChangeStatus.MODIFIED,
            additions = 1,
            deletions = 0,
            beforeText = "before\n",
            afterText = "after\n",
            hasFullSnapshot = true,
            isMove = true,
            previousPath = "before.md",
            evidence = evidence,
        )

        SessionStorage.saveTurnChanges(
            project(),
            "s-evidence",
            mapOf(0 to TurnChangeSnapshot(listOf(change), fromTools = true)),
        )

        val restored = SessionStorage.loadTurnChanges(project(), "s-evidence").getValue(0).changes.single()
        assertEquals(evidence, restored.evidence)
        assertEquals("before.md", restored.previousPath)
    }

    fun testUnknownStoredEvidenceFailsClosedForWriteback() {
        val file = PluginStateFiles.path(project(), "turn-changes-s-evidence.json")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """
            [{"ordinal":0,"changes":[{
              "path":"note.md","status":"MODIFIED","additions":1,"deletions":0,
              "beforeText":"before\n","afterText":"after\n","hasFullSnapshot":true,
              "evidence":[{"source":"FUTURE_SOURCE","confidence":"AUTHORITATIVE","basis":"TOOL_RESULT"}]
            }]}]
            """.trimIndent(),
        )

        val change = SessionStorage.loadTurnChanges(project(), "s-evidence").getValue(0).changes.single()

        assertEquals(ChangeEvidenceBasis.UNPARSED_STORED, change.evidence.single().basis)
        assertEquals(ChangeEvidenceConfidence.INFERRED, change.evidence.single().confidence)
        assertFalse(change.allowsEvidenceBasedRevert)
    }
    // --- Teardown ---

    fun testDeleteLocalSessionClearsAllPersistedState() {
        SessionStorage.togglePinned(project(), sessionInfo("s1"))
        SessionStorage.archive(project(), sessionInfo("s1"))
        SessionStorage.setCustomTitle(project(), "s1", "Doomed")
        SessionStorage.addNewSession(project(), "s1")
        SessionStorage.saveLastDuration(project(), "s1", 9L)
        SessionStorage.saveAttachments(
            project(),
            "s1",
            mapOf(0 to listOf(attachment("a", tempFile().path))),
        )
        SessionStorage.saveFileRefs(project(), "s1", mapOf(0 to listOf(FileReference("/f", 1, 2))))
        SessionStorage.saveOriginalTexts(project(), "s1", mapOf(0 to "text"))
        SessionStorage.saveInterruptedIndices(project(), "s1", setOf(2))
        SessionStorage.setBackendUserMsgCount(project(), "s1", 4)
        SessionStorage.setLastActiveSessionId(project(), "s1")
        viewStateStore.save(
            "s1",
            org.deveco.code.session.model.SessionViewState.initial().copy(anchorMessageId = "s1"),
        )
        viewStateStore.save(
            "s2",
            org.deveco.code.session.model.SessionViewState.initial().copy(anchorMessageId = "s2"),
        )
        val s1File = SessionViewStateFiles.sessionFile(project(), "s1")
        val s2File = SessionViewStateFiles.sessionFile(project(), "s2")
        awaitFiles(s1File, s2File)

        SessionStorage.deleteLocalSession(project(), "s1")

        assertTrue(SessionStorage.pinnedIds(project()).isEmpty())
        assertTrue(SessionStorage.archivedIds(project()).isEmpty())
        assertNull(SessionStorage.customTitle(project(), "s1"))
        assertTrue(SessionStorage.newSessionIds(project()).isEmpty())
        assertTrue(SessionStorage.loadLastDurations(project()).isEmpty())
        assertTrue(SessionStorage.loadAttachmentsByIndex(project(), "s1").isEmpty())
        assertTrue(SessionStorage.loadFileRefsByIndex(project(), "s1").isEmpty())
        assertTrue(SessionStorage.loadOriginalTexts(project(), "s1").isEmpty())
        assertTrue(SessionStorage.loadInterruptedIndices(project(), "s1").isEmpty())
        assertEquals(0, SessionStorage.getBackendUserMsgCount(project(), "s1"))
        assertNull(SessionStorage.lastActiveSessionId(project()))
        assertNull(viewStateStore.get("s1"))
        assertFalse(Files.exists(s1File))
        assertTrue(Files.exists(s2File))
        val index = SessionViewStateFiles.readIndex(project()).index
        assertNotNull(index)
        assertFalse(index!!.sessions.orEmpty().containsKey("s1"))
        assertTrue(index.sessions.orEmpty().containsKey("s2"))
    }

    private fun awaitFiles(vararg files: Path) {
        val deadline = System.currentTimeMillis() + 10_000
        while (files.any { !Files.exists(it) } && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        files.forEach { assertTrue("timed out waiting for $it", Files.exists(it)) }
    }
}
