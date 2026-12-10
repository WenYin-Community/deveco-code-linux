package org.deveco.code.attention

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.WindowManager
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.editor.SessionEditorRegistry
import org.deveco.code.session.editor.SessionFileEditor
import org.deveco.code.session.model.conversation.ActivityResult

private val log = logger<SessionAttentionService>()

/**
 * Project-level notifier for session events.
 *
 * Desktop delivery is self-built (in-process toast shims). No in-IDE
 * notification record is kept; attention events do not change the session list's
 * unread state, which stays owned by the session-completion path. By default the
 * session the user is currently viewing still alerts; the settings switch can
 * suppress notifications and sounds only for that session, while other sessions
 * keep alerting while the IDE is in the foreground.
 *
 * Sources:
 * - [AcpClientService] prompt outcomes (done / error): the shared
 *   [ActivityResult] so a refusal/limit turn is reported as an error;
 * - [SESSION_ATTENTION_TOPIC] for permission prompts and elicitation requests.
 */
class SessionAttentionService(private val project: Project) : Disposable {

    private val acp = project.getService(AcpClientService::class.java)
    private val settings = AttentionSettings.getInstance()
    private val desktop: DesktopNotifier = DesktopNotifierService.getInstance().asNotifier()
    private val policy = AttentionPolicy(enabled = { settings.enabled })

    @Volatile
    private var disposed = false

    /**
     * Seam for tests: production reads the platform's focus and selected editor.
     * Kept as a function so a test can describe "the user is viewing this
     * session" without a real window.
     */
    internal var watching: (String) -> Boolean = ::isWatching

    private val promptOutcomeListener: (String, ActivityResult) -> Unit = { sessionId, result ->
        attentionEventFor(result)?.let { publish(AttentionRequest(it, sessionId)) }
    }

    // Server-driven turns have no prompt RPC/stopReason; a settled turn is DONE.
    private val serverTurnDoneListener: (String) -> Unit = { sessionId ->
        publish(AttentionRequest(AttentionEvent.DONE, sessionId))
    }

    init {
        project.messageBus.connect(this).subscribe(
            SESSION_ATTENTION_TOPIC,
            SessionAttentionListener { request -> publish(request) },
        )
        project.messageBus.connect(this).subscribe(
            SESSION_ATTENTION_CLEARED_TOPIC,
            SessionAttentionClearedListener { requestId -> desktop.close(requestId) },
        )
        acp.addPromptOutcomeListener(promptOutcomeListener)
        acp.addServerTurnDoneListener(serverTurnDoneListener)
    }

    override fun dispose() {
        disposed = true
        acp.removePromptOutcomeListener(promptOutcomeListener)
        acp.removeServerTurnDoneListener(serverTurnDoneListener)
    }

    private fun publish(request: AttentionRequest) {
        ApplicationManager.getApplication().invokeLater {
            if (disposed || project.isDisposed) return@invokeLater
            val viewing = watching(request.sessionId)
            val suppress = settings.suppressWhenFocused
            val decision = policy.decide(request, suppress && viewing)
            // One INFO line per event: this is the whole suppression decision.
            log.info(
                "attention gate event=${request.event} session=${request.sessionId} " +
                    "project=${project.name} suppress=$suppress viewing=$viewing decision=${decision.label}",
            )
            if (decision is AttentionDecision.Deliver) deliver(request)
        }
    }

    private fun deliver(request: AttentionRequest) {
        if (disposed) return
        val sessionTitle = acp.sessionTitle(request.sessionId)
        val plainTitle = normalizeText(
            sessionTitle ?: SessionStorage.customTitle(project, request.sessionId)
                ?: MyMessageBundle.message("attention.title"),
            TITLE_LIMIT,
        )
        val state = request.event.name.lowercase()
        val detail = request.detail?.takeIf { it.isNotBlank() }
        val body = when (request.event) {
            AttentionEvent.DONE -> MyMessageBundle.message("attention.message.done")

            AttentionEvent.ERROR -> MyMessageBundle.message("attention.message.error")

            AttentionEvent.PERMISSION, AttentionEvent.QUESTION ->
                MyMessageBundle.message("attention.message.$state") + (detail?.let { " $it" } ?: "")
        }
        val plainBody = normalizeBody(body)
        val target =
            AttentionTarget(
                sessionId = request.sessionId,
                projectPath = project.basePath,
                title = plainTitle,
                requestId = request.requestId,
            )
        log.info(
            "attention target built session=${target.sessionId} project=${shortPath(target.projectPath)} " +
                "request=${target.requestId} titleChars=${target.title?.length ?: 0}",
        )
        log.debug("attention target path=${target.projectPath}")
        val enqueued = desktop.notify(plainTitle, plainBody, target, request.event, request.choices)
        log.info(
            "attention event=$state session=${request.sessionId} " +
                "request=${request.requestId ?: "none"} backend=desktop " +
                "result=${if (enqueued) "enqueued" else "failed"}",
        )
        if (!enqueued) {
            log.warn(
                "attention event=$state session=${request.sessionId} " +
                    "request=${request.requestId ?: "none"} result=undelivered " +
                    "reason=desktop-unavailable",
            )
        }
    }

    private fun normalizeText(value: String, limit: Int): String = stripXmlControlChars(value)
        .replace(ANSI_ESCAPE, "")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(limit)

    /**
     * Bodies may be multi-line (the permission toast keeps the rule title and the
     * concrete target on separate lines). Collapse runs of spaces/tabs per line
     * and drop blank lines, but keep the line breaks.
     */
    private fun normalizeBody(value: String): String = stripXmlControlChars(value)
        .replace(ANSI_ESCAPE, "")
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .lines()
        .map { line -> line.replace(Regex("[\\t ]+"), " ").trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")

    /**
     * True only when this exact session is the selected editor and the IDE is
     * in the foreground. Unlike the TUI probe this needs no OS calls: the
     * platform already tells us which editor the user is looking at.
     */
    private fun isWatching(sessionId: String): Boolean {
        val active = ApplicationManager.getApplication().isActive
        val frame = WindowManager.getInstance().getIdeFrame(project)
        // Another project window can own the foreground: the selection in this
        // project is then stale and must not suppress the notification.
        val focused = IdeFocusManager.getGlobalInstance().lastFocusedFrame
        val selected = FileEditorManager.getInstance(project).selectedEditor
        val registry = SessionEditorRegistry.getInstance(project)
        // `lastFocusedFrame` and `getIdeFrame` return different wrappers for the
        // same window (IdeFrameImpl vs IdeProjectFrameHelper); compare the
        // underlying Swing component instead of the wrapper identity.
        val focusedMatches = focused?.component === frame?.component
        val selectedSession =
            (selected as? SessionFileEditor)?.sessionFile?.sessionId
                ?: registry.attachedChatEditor()?.takeIf { it.component.isShowing }?.sessionFile?.sessionId
        val chatSession = registry.chatEditor()?.sessionFile?.sessionId
        val attachedSession = registry.attachedChatEditor()?.sessionFile?.sessionId
        val watching = active && frame != null && focusedMatches && selectedSession == sessionId
        // Detailed state is only needed while diagnosing; enable
        // `#org.deveco.code.attention` in Debug Log Settings.
        log.debug(
            "attention watch session=$sessionId project=${project.name} active=$active frame=${frame != null} " +
                "focusedClass=${focused?.javaClass?.simpleName} frameClass=${frame?.javaClass?.simpleName} " +
                "lastFocusedMatches=$focusedMatches selected=${selected?.javaClass?.simpleName} " +
                "selectedSession=$selectedSession chat=$chatSession attached=$attachedSession viewing=$watching",
        )
        return watching
    }

    companion object {
        private const val TITLE_LIMIT = 80
        private val ANSI_ESCAPE = Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]")
    }
}
