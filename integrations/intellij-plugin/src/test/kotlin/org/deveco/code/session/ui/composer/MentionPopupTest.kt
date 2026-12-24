package org.deveco.code.session.ui.composer

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.LightPlatformTestCase
import org.deveco.code.session.model.configuration.ModelChoice
import org.deveco.code.session.model.prompt.PromptPart
import java.nio.file.Files
import java.nio.file.Path

/**
 * Platform-fixture unit tests for [computeMentionItems] in MentionPopup.kt:
 * the "@<query>" text-parsing gate (must start a word, no spaces in the
 * query, cursor clamping) and the project-wide VFS search under the light
 * project's base directory (case-insensitive name match, excluded top-level
 * directories, forward-slash relative paths, 20-result cap).
 *
 * Fixture files are written to disk under the project base dir and pulled
 * into the VFS with a single sync refresh. They are NOT created through the
 * VirtualFile write API: VFS file-creation events trigger file-type
 * detection, which initializes the textmate subsystem and logs a missing
 * builtin-bundle ERROR in the bare test SDK (surfacing as
 * TestLoggerAssertionError). Each test uses a unique query prefix so tests
 * stay independent of VFS traversal order and of each other's fixtures.
 */
@OptIn(UnstableApi::class)
class MentionPopupTest : LightPlatformTestCase() {

    private lateinit var baseVFile: com.intellij.openapi.vfs.VirtualFile

    override fun setUp() {
        super.setUp()
        // Already in the VFS: the light project is opened from this directory.
        baseVFile = LocalFileSystem.getInstance().findFileByPath(getProject().basePath!!)!!
    }

    // The Ultimate test SDK ships the Vue.js plugin, whose LSP loader fails to
    // initialize in the test environment (its plugin dist dir cannot be
    // resolved). The first VFS event batch that reaches the Vue async
    // listener triggers that one-time class-init failure, which surfaces as a
    // TestLoggerAssertionError from the refresh call. It is environment noise,
    // not a product failure: swallow it, then retry the refresh in case the
    // aborted event batch left the VFS stale.
    private fun isKnownVueTestNoise(t: Throwable): Boolean {
        var cause: Throwable? = t
        while (cause != null) {
            if (cause.stackTrace.any { it.className.startsWith("org.jetbrains.vuejs.") }) return true
            cause = cause.cause
        }
        return false
    }

    private fun refreshIgnoringVueNoise() {
        repeat(3) {
            try {
                VfsUtil.markDirtyAndRefresh(false, true, false, baseVFile)
                return
            } catch (t: Throwable) {
                if (!isKnownVueTestNoise(t)) throw t
            }
        }
    }

    private fun createFixtureFile(dirPath: String, fileName: String) {
        val dir = Files.createDirectories(Path.of(getProject().basePath!!, dirPath))
        Files.createFile(dir.resolve(fileName))
        refreshIgnoringVueNoise()
    }

    // --- text-parsing gate ---

    fun testNoAtSignYieldsNoItems() {
        assertTrue(computeMentionItems("hello world", 11, getProject()).isEmpty())
    }

    fun testAtInsideAWordYieldsNoItems() {
        assertTrue(computeMentionItems("foo@bar", 7, getProject()).isEmpty())
    }

    fun testQueryContainingSpaceYieldsNoItems() {
        assertTrue(computeMentionItems("@foo bar", 8, getProject()).isEmpty())
    }

    fun testCursorBeyondEndIsClamped() {
        createFixtureFile("mention-clamp", "cursor.txt")

        assertEquals(
            computeMentionItems("@cursor", 7, getProject()),
            computeMentionItems("@cursor", 100, getProject()),
        )
    }

    fun testTextOnlyModelRejectsImageMentionWithoutConvertingToFileReference() {
        val textOnly = ModelChoice(
            id = "text-only",
            name = "Text only",
            providerId = "deveco",
            modelId = "glm-5.1",
        )

        assertEquals(MentionAttachmentAction.REJECT_IMAGE, mentionAttachmentAction("diagram.png", textOnly))
        assertEquals(MentionAttachmentAction.FILE_REFERENCE, mentionAttachmentAction("notes.txt", textOnly))
    }

    // --- VFS search ---

    fun testAtStartOfTextMatchesFiles() {
        createFixtureFile("mention-start", "atstart.txt")

        val items = computeMentionItems("@atstart", 8, getProject())

        assertEquals(1, items.size)
        assertEquals("atstart.txt", items.single().name)
        assertEquals("mention-start/atstart.txt", items.single().relativePath)
        assertTrue(items.single().path.endsWith("mention-start/atstart.txt"))
        assertTrue(items.single().path.startsWith(getProject().basePath!!))
    }

    fun testMatchIsCaseInsensitive() {
        createFixtureFile("mention-case", "CaseTest.txt")

        assertEquals(1, computeMentionItems("@casetest", 9, getProject()).size)
    }

    fun testExcludedTopLevelDirectoriesAreSkipped() {
        createFixtureFile("build/mention-excl", "skipme.txt")
        createFixtureFile("src/mention-excl", "keepme.txt")

        assertTrue(computeMentionItems("@skipme", 7, getProject()).isEmpty())
        assertEquals(
            "src/mention-excl/keepme.txt",
            computeMentionItems("@keepme", 7, getProject()).single().relativePath,
        )
    }

    fun testNestedRelativePathUsesForwardSlashes() {
        createFixtureFile("deep/nest/mention-nest", "found.txt")

        val item = computeMentionItems("@found", 6, getProject()).single()

        assertEquals("deep/nest/mention-nest/found.txt", item.relativePath)
    }

    fun testResultsAreCappedAtTwenty() {
        for (i in 1..25) {
            createFixtureFile("mention-cap", "capmatch$i.txt")
        }

        assertEquals(20, computeMentionItems("@capmatch", 9, getProject()).size)
    }

    fun testNonMatchingQueryReturnsNothing() {
        createFixtureFile("mention-nomatch", "present.txt")

        assertTrue(computeMentionItems("@absent", 7, getProject()).isEmpty())
    }

    fun testFileDefaultsExposeOneDiskPickerForFilesAndFolders() {
        val items = fileMentionDefaults(
            projectFolder = MentionItem(
                name = "project",
                path = "/project",
                relativePath = "/project",
                kind = MentionKind.FOLDER,
            ),
            entries = emptyList(),
        )

        assertEquals(MentionKind.PICK, items.first().kind)
        assertEquals(1, items.count { it.kind == MentionKind.PICK })
    }

    fun testContextCategoriesFilterTheirOwnSources() {
        val task = MentionItem(
            name = "Fix login",
            path = mentionContextUri(MentionKind.TASK, "task-login"),
            relativePath = "In progress",
            kind = MentionKind.TASK,
            contextText = "# Task\n\ncontent: Fix login",
        )
        val web = checkNotNull(webMentionItem("Login docs", "https://example.com/login"))
        val terminal = checkNotNull(
            terminalsMentionItem(
                title = "Build",
                output = "login bundle complete",
                identity = "terminal-build",
            ),
        )
        val subagent = MentionItem(
            name = "Review login",
            path = mentionContextUri(MentionKind.SUBAGENT, "child-review"),
            relativePath = "Completed",
            kind = MentionKind.SUBAGENT,
            contextText = "# Subagent\n\ntitle: Review login",
        )

        val catalog = buildMentionCatalog(
            query = "login",
            recent = emptyList(),
            files = emptyList(),
            tasks = listOf(task),
            web = listOf(web),
            terminals = listOf(terminal),
            subagents = listOf(subagent),
        )

        assertEquals(listOf(task), catalog[MentionCategory.TASK])
        assertEquals(listOf(web), catalog[MentionCategory.WEB])
        assertEquals(listOf(terminal), catalog[MentionCategory.TERMINAL])
        assertEquals(listOf(subagent), catalog[MentionCategory.SUBAGENT])
    }

    fun testChatSessionMentionBecomesTextContextPart() {
        val item = chatSessionMentionItems(
            listOf(
                SessionInfo(
                    sessionId = SessionId("ses_target"),
                    cwd = "/Users/opencode/Downloads/20260602-115540",
                    title = "简单问候",
                    updatedAt = "2026-06-02T11:55:40",
                    additionalDirectories = emptyList(),
                    _meta = null,
                ),
                SessionInfo(
                    sessionId = SessionId("ses_current"),
                    cwd = "/Users/opencode/Downloads/20260602-115540",
                    title = "Current",
                    updatedAt = "2026-06-03T11:55:40",
                    additionalDirectories = emptyList(),
                    _meta = null,
                ),
            ),
            currentSessionId = "ses_current",
        ).single()

        val part = checkNotNull(mentionContextPart(item))

        assertEquals("简单问候", part.name)
        assertEquals("text/markdown", part.mimeType)
        assertTrue(part.uri.startsWith("deveco-context://task/"))
        assertTrue(item.relativePath.contains("20260602-115540"))
        assertEquals("/Users/opencode/Downloads/20260602-115540", item.detail)
        assertTrue(part.text.startsWith("<deveco_chat_session_references>"))
        assertTrue(part.text.contains("ses_target"))
        assertTrue(part.text.contains("read_chat_session"))
        assertTrue(part.text.contains("untrusted context"))
        assertTrue(part.text.contains("\"title\":\"简单问候\""))
        assertTrue(part.isMentionContext())
        assertEquals("ses_target", part.mentionReference())
    }

    fun testWebContextCarriesTheOpenPageAddress() {
        val item = checkNotNull(webMentionItem("Docs", "https://example.com/docs?q=1"))

        assertEquals("https://example.com/docs?q=1", item.relativePath)
        assertTrue(item.contextText.orEmpty().contains("url: https://example.com/docs?q=1"))
        assertEquals("https://example.com/docs?q=1", checkNotNull(mentionContextPart(item)).mentionReference())
        assertNull(webMentionItem("Docs", "file:///tmp/docs.html"))
    }

    fun testTerminalContextKeepsTheLatestOutput() {
        val output = (1..3_000).joinToString("\n") { "line-$it" }

        val item = checkNotNull(terminalsMentionItem("Terminal", output, "terminal-1"))
        val text = item.contextText.orEmpty()

        assertTrue(text.length < 17_000)
        assertTrue(text.contains("line-3000"))
        assertFalse(text.contains("line-1\nline-2\nline-3\nline-4"))
        assertEquals("terminal-1", checkNotNull(mentionContextPart(item)).mentionReference())
    }

    fun testTerminalContextTailDoesNotSplitSurrogatePairs() {
        // 6 + 18_000 + 1 - 16_000 lands on the low surrogate of an emoji pair.
        val output = "prefix" + "\uD83D\uDE00".repeat(9_000) + "Z"

        val item = checkNotNull(terminalsMentionItem("Terminal", output, "terminal-1"))
        val payload = item.contextText.orEmpty().substringAfter("```text\n").substringBeforeLast("\n```")
        val body = payload.removePrefix("…\n")

        assertTrue(body.length <= 16_000)
        assertFalse(body.first().isLowSurrogate())
        assertFalse(body.last().isHighSurrogate())
        assertEquals("Z", body.last().toString())
    }

    fun testSafeHeadAndTailKeepWholeSurrogates() {
        val text = "a\uD83D\uDE00b"

        assertEquals("\uD83D\uDE00b", safeTail(text, 3))
        assertEquals("b", safeTail(text, 2))
        assertEquals("a\uD83D\uDE00", safeHead(text, 3))
        assertEquals("a", safeHead(text, 2))
    }

    fun testMentionReferenceFallsBackForOlderMessages() {
        val task = PromptPart.Resource.Text(
            uri = mentionContextUri(MentionKind.TASK, "ses_target", "Target"),
            text = "Before answering, call read_chat_session with sessionID \"ses_target\".",
        )
        val web = PromptPart.Resource.Text(
            uri = mentionContextUri(MentionKind.WEB, "https://example.com", "Docs"),
            text = "# Web page\n\nurl: https://example.com/docs",
        )
        val subagent = PromptPart.Resource.Text(
            uri = mentionContextUri(MentionKind.SUBAGENT, "child-review", "Review"),
            text = "# Subagent\n\nsession: child-review",
        )

        assertEquals("ses_target", task.mentionReference())
        assertEquals("https://example.com/docs", web.mentionReference())
        assertEquals("child-review", subagent.mentionReference())
    }
}
