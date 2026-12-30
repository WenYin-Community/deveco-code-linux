package org.deveco.code.session.panel

import androidx.compose.runtime.mutableStateMapOf
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.util.Alarm
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.SessionController
import org.deveco.code.session.SessionModelStore

/**
 * Project-level owner of side chats' [SessionController]s (§13.3).
 *
 * They stay outside [org.deveco.code.session.SessionControllerRegistry]: that
 * registry serves the single main chat tab, while a side chat must survive a
 * main-session switch without being treated as a root conversation.
 *
 * A controller survives tab switches, a collapsed panel and a main-session switch,
 * so an in-flight turn keeps running. Only the explicit close/delete paths cancel.
 * Detached idle controllers are retained in a small LRU so switching back avoids a
 * reload, while running controllers are never evicted and can always finish.
 */
class SideChatControllers(private val project: Project) : Disposable {
    private val controllers = LinkedHashMap<String, SessionController>()
    private val owners = HashMap<String, String>()
    private val retention = ArrayDeque<String>()
    private val detachedAt = HashMap<String, Long>()
    private val expiryAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)

    // One changes store per live controller, mirroring the main chat's panel
    // store: it captures turn snapshots even while the tab is hidden, and its
    // live VFS/diff work is suspended via setPanelVisible(false) on detach.
    private val stores = HashMap<String, PanelDataStore>()

    // One token per mounted SideChatSession: split editors can render the same
    // side chat at once, so only the last token leaving releases the runtime.
    private val attachments = HashMap<String, MutableSet<Any>>()

    // Backend delete in flight. The tab renders a non-interactive closing state
    // while this is set, and a failed delete can reattach the same controller.
    private val closing = mutableStateMapOf<String, Boolean>()
    private var disposed = false

    internal val isDisposed: Boolean get() = disposed || project.isDisposed

    /** EDT-only, like every other controller lifecycle call in the plugin. */
    internal fun acquire(
        ownerSessionId: String,
        sessionId: String,
        inheritedMessages: Int?,
        attachToken: Any,
    ): SessionController {
        check(!disposed && !project.isDisposed) { "Side chat controllers are disposed" }
        retention.remove(sessionId)
        detachedAt.remove(sessionId)
        owners[sessionId] = ownerSessionId
        val controller = controllers[sessionId] ?: SessionController(
            sessionId,
            project.getService(AcpClientService::class.java),
            SessionModelStore.getInstance(project),
            null,
            project,
            inheritedMessages,
        ) { }.also { controllers[sessionId] = it }
        val tokens = attachments.getOrPut(sessionId) { LinkedHashSet() }
        val firstAttach = tokens.isEmpty()
        tokens.add(attachToken)
        if (firstAttach) {
            controller.start()
            controller.markAttached()
            stores.getOrPut(sessionId) {
                PanelDataStore(project, project.getService(AcpClientService::class.java), controller, sessionId)
                    .also { it.primeTurnTracking() }
            }.setPanelVisible(true)
        }
        return controller
    }

    /** The tab stopped rendering this conversation; the turn itself keeps going. */
    internal fun detach(sessionId: String, attachToken: Any) {
        val tokens = attachments[sessionId] ?: return
        if (!tokens.remove(attachToken)) return
        if (tokens.isNotEmpty()) return
        attachments.remove(sessionId)
        performDetach(sessionId)
    }

    private fun performDetach(sessionId: String) {
        val controller = controllers[sessionId] ?: return
        // Same rule as the main registry: a controller that never completed a
        // backend load must not be cached, so reopening rebuilds and retries
        // instead of serving a stuck, prompts-blocked instance.
        // Keep it while a close is in flight: a failed delete reattaches it.
        if (!controller.isLoaded && !isClosing(sessionId)) {
            evict(sessionId)
            return
        }
        if (!controller.detached) {
            controller.markDetached {
                post {
                    // A background turn is not idle time: restart the TTL when it settles.
                    if (sessionId in detachedAt) {
                        detachedAt[sessionId] = System.currentTimeMillis()
                    }
                    prune()
                }
            }
        }
        stores[sessionId]?.setPanelVisible(false)
        retain(sessionId)
        post { prune() }
    }

    /**
     * The main chat is switching away from [ownerSessionId]. Side chats become
     * headless but keep their ACP route and running turn; no cancel is issued.
     */
    internal fun releaseOwner(ownerSessionId: String) {
        owned(ownerSessionId).forEach { sessionId ->
            // A still-mounted view owns its attachment token; its composition
            // disposal detaches it. Detaching here as well would mark the side
            // chat headless while another editor (or this editor before
            // recomposition) still renders it.
            if (attachments[sessionId].isNullOrEmpty()) performDetach(sessionId)
        }
    }

    /** Explicit teardown of a parent conversation: cancel and dispose its side chats. */
    internal fun closeOwner(ownerSessionId: String) {
        owned(ownerSessionId).forEach { close(it) }
    }

    /** Live controller of an open side chat, for panels owned by it. */
    internal fun controller(sessionId: String?): SessionController? = sessionId?.let { controllers[it] }

    /** Changes store of a live side chat, or null when it is not cached. */
    internal fun store(sessionId: String?): PanelDataStore? = sessionId?.let { stores[it] }

    /** True while the side chat's backend delete is in flight. */
    internal fun isClosing(sessionId: String?): Boolean = sessionId != null && closing[sessionId] == true

    /** True when any side chat of [ownerSessionId] still has a turn in flight. */
    internal fun hasActiveTurnForOwner(ownerSessionId: String): Boolean = owned(ownerSessionId).any { sessionId ->
        controllers[sessionId]?.isTurnActive == true ||
            project.getService(AcpClientService::class.java).isSessionRunning(sessionId)
    }

    /** Single-flight guard for the tab close; true when this call started the close. */
    internal fun beginClose(sessionId: String): Boolean {
        if (closing[sessionId] == true) return false
        closing[sessionId] = true
        return true
    }

    /** The backend delete failed: the tab and controller stay usable. */
    internal fun endClose(sessionId: String) {
        closing.remove(sessionId)
    }

    /** Persisted panel ownership remains available after the controller is evicted. */
    internal fun ownerOf(sessionId: String): String? = owners[sessionId]
        ?: project.getService(org.deveco.code.session.SessionViewStateStore::class.java).sideChatOwner(sessionId)

    /**
     * Closing the tab: stop the turn and release the controller (§13.3).
     * `session/cancel` is offloaded like the main chat's stop button does:
     * the ACP cancel blocks, and the controller's listeners are gone by the
     * time it lands, so nothing needs to observe the cancel's echo.
     * Pass `cancel = false` when the backend delete already closed the session.
     */
    internal fun close(sessionId: String, cancel: Boolean = true) {
        closing.remove(sessionId)
        detachedAt.remove(sessionId)
        val controller = controllers.remove(sessionId) ?: return
        owners.remove(sessionId)
        retention.remove(sessionId)
        attachments.remove(sessionId)
        stores.remove(sessionId)?.let { Disposer.dispose(it) }
        if (cancel) {
            ApplicationManager.getApplication().executeOnPooledThread {
                runCatching { project.getService(AcpClientService::class.java).cancelSession(sessionId) }
            }
        }
        controller.markDetached { }
        controller.dispose()
    }

    /** Drops a controller that never loaded (or is being torn down) outright. */
    private fun evict(sessionId: String) {
        retention.remove(sessionId)
        detachedAt.remove(sessionId)
        owners.remove(sessionId)
        attachments.remove(sessionId)
        closing.remove(sessionId)
        stores.remove(sessionId)?.let { Disposer.dispose(it) }
        controllers.remove(sessionId)?.dispose()
    }

    private fun owned(ownerSessionId: String): List<String> =
        owners.entries.filter { it.value == ownerSessionId }.map { it.key }

    private fun retain(sessionId: String) {
        if (disposed || project.isDisposed || sessionId !in controllers) return
        retention.remove(sessionId)
        retention.addLast(sessionId)
        detachedAt[sessionId] = System.currentTimeMillis()
    }

    private fun post(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (!disposed && !project.isDisposed) action()
        }
    }

    internal fun prune(now: Long = System.currentTimeMillis()) {
        if (disposed || project.isDisposed) return
        detachedAt.entries
            .filter { (sessionId, since) -> now - since >= IDLE_TTL_MS && isEvictable(sessionId) }
            .map { it.key }
            .toList()
            .forEach(::evict)
        while (retention.size > MAX_CACHED_SIDE_CHATS) {
            val sessionId = retention.firstOrNull(::isEvictable) ?: break
            evict(sessionId)
        }
        scheduleExpiryCheck(now)
    }

    private fun scheduleExpiryCheck(now: Long = System.currentTimeMillis()) {
        expiryAlarm.cancelAllRequests()
        if (disposed || project.isDisposed) return
        val nextExpiry = retention.asSequence()
            .filter(::isEvictable)
            .mapNotNull { detachedAt[it] }
            .minOrNull() ?: return
        val delay = (nextExpiry + IDLE_TTL_MS - now)
            .coerceIn(0L, Int.MAX_VALUE.toLong())
            .toInt()
        expiryAlarm.addRequest({ prune() }, delay)
    }

    /** Running turns always survive; only detached idle controllers are evictable. */
    private fun isEvictable(sessionId: String): Boolean {
        if (isClosing(sessionId)) return false
        val controller = controllers[sessionId] ?: return false
        if (!controller.detached || controller.isTurnActive) return false
        return !project.getService(AcpClientService::class.java).isSessionRunning(sessionId)
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        expiryAlarm.cancelAllRequests()
        controllers.keys.toList().forEach { runCatching { close(it) } }
        owners.clear()
        retention.clear()
        detachedAt.clear()
        attachments.clear()
        closing.clear()
    }

    companion object {
        // Idle headless controllers keep tab-switch latency low; active turns are
        // never evicted, and the cap prevents old conversations from accumulating.
        private const val MAX_CACHED_SIDE_CHATS = 10
        private const val IDLE_TTL_MS = 15 * 60 * 1000L

        fun getInstance(project: Project): SideChatControllers = project.getService(SideChatControllers::class.java)
    }
}
