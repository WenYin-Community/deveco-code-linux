package org.deveco.code.attention

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.SharedAcpBackend
import org.deveco.code.session.SessionStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.awt.Frame

/**
 * Wires the project service end to end with the seams that would otherwise need
 * a desktop or a real window: the OS notifier and the focus/editor probe.
 * Everything below them (policy, copy, cleared-topic close) is production code.
 */
class SessionAttentionServiceTest : LightPlatformTestCase() {

    private class FakeDesktop : DesktopNotifier {
        val delivered = mutableListOf<AttentionEvent>()
        val titles = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val actions = mutableListOf<List<AttentionChoice>>()
        val targets = mutableListOf<AttentionTarget?>()
        val closed = mutableListOf<String>()

        override fun notify(
            title: String,
            text: String,
            target: AttentionTarget?,
            event: AttentionEvent,
            choices: List<AttentionChoice>,
        ): Boolean {
            delivered += event
            titles += title
            bodies += text
            actions += choices
            targets += target
            return true
        }

        override fun close(key: String) {
            closed += key
        }
    }

    private lateinit var desktop: FakeDesktop
    private lateinit var settings: AttentionSettings
    private lateinit var service: SessionAttentionService

    override fun setUp() {
        super.setUp()
        desktop = FakeDesktop()
        settings = AttentionSettings()
        val app = ApplicationManager.getApplication() as ComponentManagerImpl
        app.replaceServiceInstance(AttentionSettings::class.java, settings, testRootDisposable)
        app.replaceServiceInstance(
            DesktopNotifierService::class.java,
            DesktopNotifierService(desktop, initialize = false),
            testRootDisposable,
        )
        app.replaceServiceInstance(SharedAcpBackend::class.java, SharedAcpBackend(), testRootDisposable)
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            AcpClientService::class.java,
            AcpClientService(getProject()),
            testRootDisposable,
        )

        service = SessionAttentionService(getProject())
        // The service subscribes to the project bus; dispose it with the test so
        // a later test method cannot be answered by a previous test's instance.
        Disposer.register(testRootDisposable, service)
    }

    private fun publish(request: AttentionRequest) {
        getProject().messageBus.syncPublisher(SESSION_ATTENTION_TOPIC).onAttention(request)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    fun testCredentialPromptsRequireReviewInTheOriginalSession() {
        val commands = listOf(
            "curl 'https://example.org/?page=1&Signature=demo123'",
            "curl 'https://example.org/?X-Amz-Signature=demo123'",
            "curl 'https://example.org/?auth_code=demo123'",
            "curl 'https://example.org/?sid=demo123'",
            "curl 'https://example.org/?session_id=demo123'",
            "curl 'https://example.org/?code=demo123'",
            "curl 'https://example.org/?token=demo123'",
            "curl 'https://example.org/?api_key=demo123'",
            "curl 'https://example.org/?auth=demo123'",
            "curl 'https://example.org/?sig=demo123'",
            "curl 'https://example.org/?session=demo123'",
            "curl 'https://example.org/?key=demo123'",
            "curl -su alice:demo123 example.org",
            "curl -sb sid=demo123 example.org",
            "curl -sSH X:demo123 example.org",
            "curl -x proxy -U alice:demo123",
            "echo ok && CURL.exe -su alice:demo123",
            "mysql -pdemo123",
            "docker login -p demo123",
            "sshpass -p demo123 ssh host",
            "sqlcmd -P demo123",
            "deploy --user alice:demo123",
            "redis-cli -a demo123 ping",
            "REDISCLI_AUTH=demo123 redis-cli ping",
            "curl -b sid=demo123 example.org",
            "openssl rsa -passin pass:demo123",
            "deploy --password demo123",
            "git clone https://alice:demo123@example.org/repo",
            "Authorization: Bearer demo123",
        )
        commands.forEachIndexed { index, command ->
            publish(
                AttentionRequest(
                    AttentionEvent.PERMISSION,
                    "ses_1",
                    detail = permissionToastDetail("Shell", command),
                    requestId = "perm-$index",
                    choices = listOf(AttentionChoice("once", "Allow once", false)),
                ),
            )
            assertFalse(desktop.bodies.last().contains("demo123"))
            val review = desktop.actions.last().single()
            assertEquals("details", review.id)
            assertEquals(AttentionAction.Open, review.action)
            assertFalse(review.isReject)
            assertEquals("perm-$index", desktop.targets.last()?.requestId)
            assertEquals("ses_1", desktop.targets.last()?.sessionId)
        }
    }

    fun testOrdinaryOptionsAndQueriesKeepThePermissionPreview() {
        listOf(
            "curl 'https://example.org/?status_code=200'",
            "curl 'https://example.org/?page=1'",
            "curl 'https://example.org/?q=hello&lang=zh'",
            "git show " + "0123456789abcdefabcd".repeat(2),
            "echo " + "a".repeat(47),
            "mkdir -p build",
            "git add -p",
            "python -u script.py",
            "ssh -p 2222 host",
            "curl -fsSL example.org",
            "curl -o build.zip example.org",
            "mysql -P 3306",
            "docker run -p 8080:80 web",
        ).forEach { assertFalse(it, hasPermissionCredentials(it)) }
    }

    fun testPermissionDeliversTheConcreteDetail() {
        publish(
            AttentionRequest(
                AttentionEvent.PERMISSION,
                "ses_1",
                choices = listOf(AttentionChoice("once", "Allow once", false)),
                detail = "rm -rf /tmp/x",
                requestId = "perm-1",
            ),
        )

        assertEquals(listOf(AttentionEvent.PERMISSION), desktop.delivered)
        assertTrue(desktop.bodies.single().contains("rm -rf /tmp/x"))
        assertEquals("once", desktop.actions.single().single().id)
    }

    fun testPermissionChecksFullTitleBeforeTruncation() {
        val sessionId = "ses_title_boundary"
        val prefix = "Review ".repeat(10)
        SessionStorage.setCustomTitle(getProject(), sessionId, prefix + "a".repeat(48))
        try {
            publish(
                AttentionRequest(
                    AttentionEvent.PERMISSION,
                    sessionId,
                    detail = "git status",
                    requestId = "perm-title",
                    choices = listOf(AttentionChoice("once", "Allow once", false)),
                ),
            )

            assertFalse(desktop.titles.single().contains(prefix))
            assertEquals(desktop.titles.single(), desktop.targets.single()?.title)
            assertFalse(desktop.bodies.single().contains("git status"))
            val review = desktop.actions.single().single()
            assertEquals("details", review.id)
            assertEquals(AttentionAction.Open, review.action)
            assertFalse(review.isReject)
        } finally {
            SessionStorage.removeCustomTitle(getProject(), sessionId)
        }
    }

    fun testPermissionBodyKeepsTheRuleTitleAndTargetOnSeparateLines() {
        publish(
            AttentionRequest(
                AttentionEvent.PERMISSION,
                "ses_2",
                detail = "该操作需要访问外部目录，请授权使用\n/Users/example/project",
                requestId = "perm-2",
            ),
        )

        assertTrue(
            desktop.bodies.single().contains("该操作需要访问外部目录，请授权使用\n/Users/example/project"),
        )
    }

    fun testDoneDeliversWhenTheUserIsNotWatchingIt() {
        publish(AttentionRequest(AttentionEvent.DONE, "ses_2"))

        assertEquals(listOf(AttentionEvent.DONE), desktop.delivered)
    }

    fun testTheMasterSwitchSuppressesEveryEvent() {
        settings.setEnabled(false)

        publish(AttentionRequest(AttentionEvent.PERMISSION, "ses_3", requestId = "perm-2"))
        publish(AttentionRequest(AttentionEvent.DONE, "ses_3"))

        assertTrue(desktop.delivered.isEmpty())
    }

    fun testSuppressionSkipsOnlyTheSessionOnScreen() {
        settings.setSuppressWhenFocused(true)
        service.watching = { it == "ses_watched" }

        publish(AttentionRequest(AttentionEvent.DONE, "ses_watched"))

        assertTrue(desktop.delivered.isEmpty())

        // Another session still alerts while suppression is on.
        publish(AttentionRequest(AttentionEvent.DONE, "ses_other"))

        assertEquals(listOf(AttentionEvent.DONE), desktop.delivered)
    }

    fun testTurningSuppressionOffNotifiesTheWatchedSessionAgain() {
        service.watching = { true }
        settings.setSuppressWhenFocused(true)

        publish(AttentionRequest(AttentionEvent.DONE, "ses_1"))
        assertTrue(desktop.delivered.isEmpty())

        settings.setSuppressWhenFocused(false)
        publish(AttentionRequest(AttentionEvent.DONE, "ses_1"))

        assertEquals(listOf(AttentionEvent.DONE), desktop.delivered)
    }

    fun testQuestionDeliversTheConcreteQuestion() {
        publish(AttentionRequest(AttentionEvent.QUESTION, "ses_q", detail = "Which config?"))

        assertEquals(listOf(AttentionEvent.QUESTION), desktop.delivered)
        assertTrue(desktop.bodies.single().contains("Which config?"))
    }

    fun testAttentionEventsDoNotTouchTheUnreadMarker() {
        publish(AttentionRequest(AttentionEvent.PERMISSION, "ses_1", requestId = "perm-1"))
        publish(AttentionRequest(AttentionEvent.QUESTION, "ses_q", detail = "Which config?"))
        publish(AttentionRequest(AttentionEvent.DONE, "ses_2"))

        val unread = SessionStorage.unreadIds(getProject())
        assertFalse(unread.contains("ses_1"))
        assertFalse(unread.contains("ses_q"))
        assertFalse(unread.contains("ses_2"))
    }

    fun testAClearedRequestClosesTheMatchingToast() {
        getProject().messageBus.syncPublisher(SESSION_ATTENTION_CLEARED_TOPIC).onCleared("perm-1")

        assertEquals(listOf("perm-1"), desktop.closed)
    }

    fun testMinimizedChatStillDeliversWhenTheApplicationIsActive() {
        settings.setSuppressWhenFocused(true)
        service.watching = { sessionId ->
            isViewingSession(
                applicationActive = true,
                editorShowing = true,
                windowActive = true,
                windowState = Frame.MAXIMIZED_BOTH or Frame.ICONIFIED,
                selectedSession = "ses_1",
                sessionId = sessionId,
            )
        }

        publish(AttentionRequest(AttentionEvent.DONE, "ses_1"))
        publish(AttentionRequest(AttentionEvent.PERMISSION, "ses_1", requestId = "perm-1"))

        assertEquals(listOf(AttentionEvent.DONE, AttentionEvent.PERMISSION), desktop.delivered)
    }

    fun testInactiveChatWindowDoesNotSuppressEvenIfTheEditorIsShowing() {
        assertFalse(
            isViewingSession(
                applicationActive = true,
                editorShowing = true,
                windowActive = false,
                windowState = Frame.NORMAL,
                selectedSession = "ses_1",
                sessionId = "ses_1",
            ),
        )
    }

    fun testOnlyVisibleChatInActiveWindowCountsAsViewing() {
        fun viewing(showing: Boolean, sessionId: String) = isViewingSession(
            applicationActive = true,
            editorShowing = showing,
            windowActive = true,
            windowState = Frame.MAXIMIZED_BOTH,
            selectedSession = "ses_1",
            sessionId = sessionId,
        )

        assertTrue(viewing(true, "ses_1"))
        assertFalse(viewing(false, "ses_1"))
        assertFalse(viewing(true, "ses_other"))
    }
}
