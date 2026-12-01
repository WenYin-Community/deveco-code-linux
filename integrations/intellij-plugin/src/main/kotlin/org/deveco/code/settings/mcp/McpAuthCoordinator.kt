package org.deveco.code.settings.mcp

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.ui.Messages
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService

/**
 * FR-8 OAuth flow for the MCP settings page, split out of the configurable
 * (C4). Owns the auto flow (backend opens the system browser and the HTTP
 * call waits for the callback), the waiting/cancel UX state, and the manual
 * fallback when the local browser callback is unavailable. All state changes
 * notify [onStateChanged] so the page can refresh its rows and detail area.
 *
 * Page lifetime: [isActive] gates every EDT callback — after the page's
 * disposeUIResources no dialog, browser open or refresh may fire, while a
 * flow still in flight keeps running on the backend so its credentials can
 * still be saved and picked up on the next open. The dropped completions
 * also mean nobody would ever release the flow bookkeeping, so
 * disposeUIResources calls [reset] as the same defensive disposal the
 * reload latch gets. A Disposable registration would instead freeze the
 * coordinator for good at the first dispose; the page is a Configurable
 * that outlives its panel, not a service-owned object in the Disposer
 * tree (integrations/intellij-plugin/AGENTS.md:54).
 *
 * Flow starts re-validate [canStart] at the moment a flow really begins:
 * the failure dialog's manual fallback and the empty-URL auto rerun fire
 * minutes after the original click, when its applyBusy/overridden gate
 * result is stale — an Apply batch may have started meanwhile (review
 * round 3).
 */
internal class McpAuthCoordinator(
    private val service: AcpClientService,
    private val isActive: () -> Boolean,
    private val canStart: (name: String) -> Boolean,
    private val onStateChanged: () -> Unit,
) {
    private val log = Logger.getInstance(McpAuthCoordinator::class.java)
    private val flows = McpAuthFlowState()

    /** Model-page edtRender pattern: pooled-thread completions must run while
     *  the modal Settings dialog is open — a plain invokeLater queues behind
     *  it (waiting-state refreshes and dialogs would only pop after the page
     *  closed) — and must be dropped once the page is gone (checked at run
     *  time, not queue time, so a close in between still suppresses). */
    private fun edtRender(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater({ if (isActive()) block() }, ModalityState.any())
    }

    fun isAuthenticating(name: String): Boolean = flows.inFlight(name)

    /** 「去认证」: the auto flow — the backend opens the system browser and
     *  the call waits for the local callback (≥5 min HTTP timeout). */
    fun start(name: String) {
        if (!canStart(name)) {
            // Refused at real flow start (the click's gates can be stale by
            // now — see the class doc). Silent refusal, log for
            // observability: the page is busy-greyed in the Apply case.
            log.info("MCP auth start refused by gate: server=$name")
            return
        }
        val generation = flows.begin(name)
        if (generation == null) {
            // A flow is still in flight (or its cancel cleanup is, possibly
            // with the completion only queued on the EDT) — a second click
            // must not spawn a second flow, but the suppression must be
            // visible or the retry looks like a silent no-op to the user.
            log.info("MCP auth start ignored: flow already in flight for server=$name")
            return
        }
        onStateChanged()
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching { service.mcpAuthenticate(name) }
            edtRender {
                val superseded = flows.generationOf(name) != generation
                val cancelled = !flows.isWaiting(name)
                flows.finish(name, generation)
                onStateChanged()
                // Observability: the auto flow's real outcome only lives in
                // this completion — log it so a misbehaving flow is diagnosable
                // from idea.log instead of only from the row's stale status.
                log.info(
                    "MCP auth finished: server=$name outcome=" +
                        (
                            result.getOrNull()?.let { st -> st.status + (st.error?.let { " ($it)" } ?: "") }
                                ?: (
                                    "error: " +
                                        (
                                            result.exceptionOrNull()?.message
                                                ?: result.exceptionOrNull()?.javaClass?.simpleName
                                            )
                                    )
                            ) +
                        " cancelled=$cancelled superseded=$superseded",
                )
                // Cancelled while in flight (its DELETE auth already cleaned
                // up) or superseded by a newer flow for the same server: the
                // stale result must not pop an error.
                if (cancelled || superseded) return@edtRender
                val status = result.getOrNull()
                if (result.isSuccess && status?.status == McpStatuses.CONNECTED) return@edtRender
                // FR-8: refresh once and show the error; offer the manual flow
                // for the callback-unavailable case.
                val error = result.exceptionOrNull()?.message ?: status?.error ?: status?.status
                if (
                    Messages.showYesNoDialog(
                        MyMessageBundle.message("settings.mcp.auth.failedManual", error ?: "failed"),
                        MyMessageBundle.message("settings.mcp.auth.title"),
                        Messages.getErrorIcon(),
                    ) == Messages.YES
                ) {
                    startManual(name)
                }
            }
        }
    }

    /** 「取消认证」: cancels the pending wait and clears the saved credentials
     *  (DELETE /mcp/:name/auth — FR-8; safe no-op server-side). The row keeps
     *  its waiting state until the DELETE lands — a restart before that would
     *  be disrupted by the late DELETE, which clears the server-side pending
     *  wait by name whichever flow currently owns it. */
    fun cancel(name: String) {
        if (!flows.cancel(name)) return
        log.info("MCP auth cancel requested: server=$name")
        onStateChanged()
        ApplicationManager.getApplication().executeOnPooledThread {
            val removed = runCatching { service.mcpAuthRemove(name) }
            // A failed DELETE leaves the server-side wait to its own timeout —
            // the UI already treats the flow as cancelled, so only log it.
            removed.exceptionOrNull()?.let { log.warn("MCP auth removal failed for $name", it) }
            edtRender {
                flows.cancelCleanupDone(name)
                onStateChanged()
            }
        }
    }

    /** Page dispose (disposeUIResources): the EDT completions are gated by the
     *  open page, so whatever is still in flight is dropped with it — the
     *  waiting/cancelling bookkeeping is released here as the defensive twin
     *  of the reload latch release (nothing left set at teardown; the page
     *  is not reused after dispose today). The generation counter survives
     *  in [McpAuthFlowState] so a pre-dispose completion can never collide
     *  with a later flow's stamp. */
    fun reset() {
        flows.reset()
    }

    /** Manual fallback (FR-8): get the authorization URL, open it in the
     *  browser, then submit the user-pasted code. Tracked in the same
     *  in-flight state as the auto flow, so the row keeps its waiting state
     *  during code entry (a second flow cannot start) and「取消认证」stays
     *  available; abandoning the input cleans the server-side pending flow
     *  through the same cancel window. [canStart] is re-checked here too:
     *  the fallback is clicked in the failure dialog, minutes after the
     *  original 去认证 whose gate result is stale by then. */
    private fun startManual(name: String) {
        if (!canStart(name)) {
            log.info("MCP manual auth start refused by gate: server=$name")
            return
        }
        val generation = flows.begin(name) ?: return
        onStateChanged()
        ApplicationManager.getApplication().executeOnPooledThread {
            val started = runCatching { service.mcpAuthStart(name) }
            edtRender {
                val superseded = flows.generationOf(name) != generation
                val cancelled = !flows.isWaiting(name)
                if (cancelled || superseded) {
                    flows.finish(name, generation)
                    onStateChanged()
                    return@edtRender
                }
                val info = started.getOrNull()
                if (info == null) {
                    flows.finish(name, generation)
                    onStateChanged()
                    Messages.showErrorDialog(
                        started.exceptionOrNull()?.message ?: "failed",
                        MyMessageBundle.message("settings.mcp.auth.title"),
                    )
                    return@edtRender
                }
                if (info.authorizationUrl == null) {
                    // The server connected directly with existing credentials
                    // (the auto flow's finishAuth already saved them after a
                    // client timeout, or another project authenticated the
                    // same-name server — credentials are shared per name), so
                    // there is no URL to open. Release this flow and rerun the
                    // auto flow: its startAuth direct-connect branch stores
                    // the connection and reports connected. start() re-checks
                    // the gates before the rerun really begins. The client
                    // this response carried is the backend's to release — the
                    // /auth cleanup (close it, clear the oauthState, a
                    // generation check on the path) is delivered by PR #1823.
                    flows.finish(name, generation)
                    onStateChanged()
                    start(name)
                    return@edtRender
                }
                BrowserUtil.browse(info.authorizationUrl)
                val code = Messages.showInputDialog(
                    MyMessageBundle.message("settings.mcp.auth.codePrompt"),
                    MyMessageBundle.message("settings.mcp.auth.title"),
                    null,
                )?.trim().orEmpty()
                if (code.isEmpty()) {
                    // Abandoned before the code: same cleanup as an explicit
                    // cancel — release the row and DELETE the server-side
                    // pending flow, blocking a restart until it lands.
                    cancel(name)
                    return@edtRender
                }
                ApplicationManager.getApplication().executeOnPooledThread {
                    val done = runCatching { service.mcpAuthCallback(name, code) }
                    edtRender {
                        val doneSuperseded = flows.generationOf(name) != generation
                        val doneCancelled = !flows.isWaiting(name)
                        flows.finish(name, generation)
                        onStateChanged()
                        if (doneCancelled || doneSuperseded) return@edtRender
                        val status = done.getOrNull()
                        if (done.isFailure || status?.status != McpStatuses.CONNECTED) {
                            Messages.showErrorDialog(
                                done.exceptionOrNull()?.message ?: status?.error ?: status?.status ?: "failed",
                                MyMessageBundle.message("settings.mcp.auth.failed"),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Pure per-server flow bookkeeping for [McpAuthCoordinator], UI-free so the
 *  generation/staleness transitions are unit-testable: waiting and
 *  cancel-cleanup tracking plus the completion generation that keeps a
 *  cancelled or superseded flow's late result silent — and its finish from
 *  releasing a newer flow's waiting state. */
internal class McpAuthFlowState {
    private val waiting = mutableSetOf<String>()

    /** Servers whose cancel DELETE auth is still in flight; the row keeps its
     *  waiting state for that window so an early restart cannot be disrupted
     *  by the late DELETE. */
    private val cancelling = mutableSetOf<String>()
    private val generations = mutableMapOf<String, Int>()

    /** A flow is waiting for the user (browser or manual code entry) or its
     *  cancel cleanup is still in flight — the row shows the waiting state. */
    fun inFlight(name: String): Boolean = name in waiting || name in cancelling

    fun isWaiting(name: String): Boolean = name in waiting

    /** Begin a flow and stamp its completion generation; null — with no state
     *  change — while one is in flight: a second start must not spawn a second
     *  flow, and one during the cancel window would be disrupted by the late
     *  DELETE (it clears the server-side pending wait by name). */
    fun begin(name: String): Int? {
        if (name in cancelling || !waiting.add(name)) return null
        generations[name] = (generations[name] ?: 0) + 1
        return generations[name]
    }

    /** The current completion stamp; a completion whose stamp is no longer
     *  current belongs to a cancelled or superseded flow. */
    fun generationOf(name: String): Int = generations[name] ?: 0

    /** Release the waiting state at a completion — but only when the
     *  completion's [generation] is still the current stamp: a superseded
     *  flow's late finish must not release the waiting state a newer flow
     *  owns (the row would leave its waiting UI and a second backend flow
     *  could start alongside the running one). A cancelled flow's finish is
     *  a mismatched no-op — cancel already removed the waiting entry. */
    fun finish(name: String, generation: Int) {
        if (generations[name] != generation) return
        waiting.remove(name)
    }

    /** Cancel the waiting flow — its late completion goes silent via the
     *  generation bump — and open the cancel-cleanup window until the DELETE
     *  auth lands ([cancelCleanupDone]). False when no flow waits. */
    fun cancel(name: String): Boolean {
        if (!waiting.remove(name)) return false
        generations[name] = (generations[name] ?: 0) + 1
        cancelling.add(name)
        return true
    }

    fun cancelCleanupDone(name: String) {
        cancelling.remove(name)
    }

    /** Defensive dispose (disposeUIResources): the EDT completions are gated
     *  by the open page, so whatever is still in flight is dropped with it
     *  and no completion will release these entries — the page today is not
     *  reused after dispose (pollParent is one-shot), this only keeps the
     *  teardown as consistent as the reload latch. The generation counter
     *  survives on purpose: a pre-dispose flow's late completion must keep
     *  missing the current stamp — clearing the counter would restart the
     *  numbering and could collide a stale generation with the next flow's
     *  first stamp, releasing ITS waiting state (the exact race finish's
     *  guard exists to prevent). */
    fun reset() {
        waiting.clear()
        cancelling.clear()
    }
}
