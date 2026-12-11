package org.deveco.code.session.panel

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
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

    // One changes store per live controller, mirroring the main chat's panel
    // store: it captures turn snapshots even while the tab is hidden, and its
    // live VFS/diff work is suspended via setPanelVisible(false) on detach.
    private val stores = HashMap<String, PanelDataStore>()
    private var disposed = false

    /** EDT-only, like every other controller lifecycle call in the plugin. */
    internal fun acquire(ownerSessionId: String, sessionId: String, inheritedMessages: Int?): SessionController {
        retention.remove(sessionId)
        owners[sessionId] = ownerSessionId
        val controller = controllers[sessionId] ?: SessionController(
            sessionId,
            project.getService(AcpClientService::class.java),
            SessionModelStore.getInstance(project),
            null,
            project,
            inheritedMessages,
        ) { }.also { controllers[sessionId] = it }
        controller.start()
        controller.markAttached()
        stores.getOrPut(sessionId) {
            PanelDataStore(project, project.getService(AcpClientService::class.java), controller, sessionId)
                .also { it.primeTurnTracking() }
        }.setPanelVisible(true)
        return controller
    }

    /** The tab stopped rendering this conversation; the turn itself keeps going. */
    internal fun detach(sessionId: String) {
        val controller = controllers[sessionId] ?: return
        // Same rule as the main registry: a controller that never completed a
        // backend load must not be cached, so reopening rebuilds and retries
        // instead of serving a stuck, prompts-blocked instance.
        if (!controller.isLoaded) {
            evict(sessionId)
            return
        }
        if (!controller.detached) controller.markDetached { post { prune() } }
        stores[sessionId]?.setPanelVisible(false)
        retain(sessionId)
        post { prune() }
    }

    /**
     * The main chat is switching away from [ownerSessionId]. Side chats become
     * headless but keep their ACP route and running turn; no cancel is issued.
     */
    internal fun releaseOwner(ownerSessionId: String) {
        owned(ownerSessionId).forEach { detach(it) }
    }

    /** Explicit teardown of a parent conversation: cancel and dispose its side chats. */
    internal fun closeOwner(ownerSessionId: String) {
        owned(ownerSessionId).forEach { close(it) }
    }

    /** Live controller of an open side chat, for panels owned by it. */
    internal fun controller(sessionId: String?): SessionController? = sessionId?.let { controllers[it] }

    /** Changes store of a live side chat, or null when it is not cached. */
    internal fun store(sessionId: String?): PanelDataStore? = sessionId?.let { stores[it] }

    /** Persisted panel ownership remains available after the controller is evicted. */
    internal fun ownerOf(sessionId: String): String? = owners[sessionId]
        ?: project.getService(org.deveco.code.session.SessionViewStateStore::class.java).sideChatOwner(sessionId)

    /**
     * Closing the tab: stop the turn and release the controller (§13.3).
     * `session/cancel` is offloaded like the main chat's stop button does:
     * the ACP cancel blocks, and the controller's listeners are gone by the
     * time it lands, so nothing needs to observe the cancel's echo.
     */
    internal fun close(sessionId: String) {
        val controller = controllers.remove(sessionId) ?: return
        owners.remove(sessionId)
        retention.remove(sessionId)
        stores.remove(sessionId)?.let { Disposer.dispose(it) }
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { project.getService(AcpClientService::class.java).cancelSession(sessionId) }
        }
        controller.markDetached { }
        controller.dispose()
    }

    /** Drops a controller that never loaded (or is being torn down) outright. */
    private fun evict(sessionId: String) {
        retention.remove(sessionId)
        owners.remove(sessionId)
        stores.remove(sessionId)?.let { Disposer.dispose(it) }
        controllers.remove(sessionId)?.dispose()
    }

    private fun owned(ownerSessionId: String): List<String> =
        owners.entries.filter { it.value == ownerSessionId }.map { it.key }

    private fun retain(sessionId: String) {
        if (disposed || project.isDisposed || sessionId !in controllers) return
        retention.remove(sessionId)
        retention.addLast(sessionId)
    }

    private fun post(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (!disposed && !project.isDisposed) action()
        }
    }

    private fun prune() {
        if (disposed || project.isDisposed) return
        while (retention.size > MAX_CACHED_SIDE_CHATS) {
            val sessionId = retention.firstOrNull(::isEvictable) ?: return
            retention.remove(sessionId)
            val controller = controllers.remove(sessionId) ?: continue
            owners.remove(sessionId)
            stores.remove(sessionId)?.let { Disposer.dispose(it) }
            controller.dispose()
        }
    }

    /** Running turns always survive; only detached idle controllers are evictable. */
    private fun isEvictable(sessionId: String): Boolean {
        val controller = controllers[sessionId] ?: return false
        if (!controller.detached || controller.isTurnActive) return false
        return !project.getService(AcpClientService::class.java).isSessionRunning(sessionId)
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        controllers.keys.toList().forEach { runCatching { close(it) } }
        owners.clear()
        retention.clear()
    }

    companion object {
        // Idle headless controllers keep tab-switch latency low; active turns are
        // never evicted, and the cap prevents old conversations from accumulating.
        private const val MAX_CACHED_SIDE_CHATS = 10

        fun getInstance(project: Project): SideChatControllers = project.getService(SideChatControllers::class.java)
    }
}
