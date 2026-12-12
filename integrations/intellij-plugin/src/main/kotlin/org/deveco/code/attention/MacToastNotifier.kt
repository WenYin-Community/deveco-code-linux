package org.deveco.code.attention

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private val log = logger<MacToastNotifier>()

/** Action id the shim reports when the notification body itself is clicked. */
internal const val MAC_ACTION_DEFAULT = "com.apple.UNNotificationDefaultActionIdentifier"

/** Action id reported when the user dismisses the notification without acting. */
internal const val MAC_ACTION_DISMISS = "com.apple.UNNotificationDismissActionIdentifier"

/** Prefix for a permission/question answer button; the ACP option id follows. */
private const val MAC_ACTION_ANSWER = "answer:"

/** Prefix for a button that only reopens the session. */
private const val MAC_ACTION_OPEN = "open:"

/** macOS renders at most four actions per notification. */
private const val MAX_ACTIONS = 4

private const val APP_NAME = "DevEco Code"
private const val DYLIB_NAME = "libnotify_shim.dylib"
private const val DYLIB_RESOURCE = "/native/darwin/libnotify_shim.dylib"

/** ABI version the host was built against (native/notify/include/notify_shim.h). */
private const val MAC_API_VERSION = 2

/** Rejects a dylib built for another ABI before any other symbol is called. */
internal fun macApiSupported(library: MacNotifyLibrary): Boolean =
    runCatching { library.DevNotifyApiVersion() }.getOrDefault(-1) == MAC_API_VERSION

/** JNA binding for `libnotify_shim.dylib`. */
// Native exports are CamelCase by ABI; ktlint's function-naming rule would
// otherwise force lowercase Kotlin names that JNA could not resolve.
@Suppress("ktlint:standard:function-naming")
internal interface MacNotifyLibrary : Library {
    fun DevNotifyApiVersion(): Int

    fun DevNotifyInit(appNameUtf8: String?): Int

    fun DevNotifyShow(jsonUtf8: String?): Long

    fun DevNotifyClose(idUtf8: String?): Int

    fun DevNotifyShutdown(): Int

    fun DevNotifySetCallback(callback: MacNotifyCallback?, user: Pointer?)

    fun DevNotifyLastError(): String?
}

internal fun interface MacNotifyCallback : Callback {
    fun invoke(idUtf8: String?, action_utf8: String?, input_utf8: String?, user: Pointer?)
}

/**
 * The JSON payload the shim turns into a `UNNotificationRequest`.
 *
 * Kept pure so escaping, deduplication and the action budget can be tested
 * without loading the dylib or touching the notification center.
 */
internal fun macNotifyPayload(key: String, title: String, body: String, choices: List<AttentionChoice>): String {
    val actions = truncateActions(validChoices(choices), MAX_ACTIONS)
    val actionsJson = actions.joinToString(",") { choice ->
        val id = when (val action = choice.action) {
            AttentionAction.Open -> MAC_ACTION_OPEN + choice.id
            is AttentionAction.Answer -> MAC_ACTION_ANSWER + action.optionId
        }.let(::jsonEscape)
        val label = jsonEscape(choice.label)
        "{\"id\":\"$id\",\"label\":\"$label\",\"destructive\":${choice.isReject}}"
    }
    return buildString {
        append("{\"id\":\"").append(jsonEscape(key)).append("\"")
        append(",\"title\":\"").append(jsonEscape(title)).append("\"")
        append(",\"body\":\"").append(jsonEscape(body)).append("\"")
        append(",\"actions\":[").append(actionsJson).append("]")
        // Completion/error notifications carry no inline reply; the keys stay in
        // the payload because the native shim expects the fields.
        append(",\"reply\":false")
        append(",\"placeholder\":\"\"")
        append(",\"submit\":\"\"")
        append('}')
    }
}

/** Drops blank entries and duplicate ids; both break `UNNotificationCategory`. */
private fun validChoices(choices: List<AttentionChoice>): List<AttentionChoice> = choices
    .filter { it.id.isNotBlank() && it.label.isNotBlank() }
    .distinctBy { it.id }

/**
 * Keeps a rejection path when the budget cuts the list: the last slot is
 * replaced by the first reject if no reject survived the truncation.
 */
private fun truncateActions(choices: List<AttentionChoice>, budget: Int): List<AttentionChoice> {
    if (choices.size <= budget) return choices
    val kept = choices.take(budget).toMutableList()
    if (kept.none { it.isReject }) {
        choices.firstOrNull { it.isReject }?.let { kept[kept.lastIndex] = it }
    }
    return kept
}

/**
 * Maps a shim activation back to IDE work. Returns null for identifiers this
 * build does not produce, so an unexpected action is ignored instead of opening
 * a random session.
 */
internal fun macAction(action: String): AttentionAction? = when {
    action == MAC_ACTION_DEFAULT -> AttentionAction.Open

    action.startsWith(MAC_ACTION_OPEN) && action.length > MAC_ACTION_OPEN.length -> AttentionAction.Open

    action.startsWith(MAC_ACTION_ANSWER) && action.length > MAC_ACTION_ANSWER.length ->
        AttentionAction.Answer(action.removePrefix(MAC_ACTION_ANSWER))

    else -> null
}

private fun jsonEscape(value: String): String = buildString(value.length + 8) {
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")

            '\\' -> append("\\\\")

            '\n' -> append("\\n")

            '\r' -> append("\\r")

            '\t' -> append("\\t")

            else ->
                if (c.code < 0x20 || c.code == 0x7f) append(' ') else append(c)
        }
    }
}

/**
 * macOS desktop notifications through the in-process `libnotify_shim.dylib`
 * (legacy NSUserNotificationCenter), mirroring the Windows toast shim: no
 * helper process, activations arrive as a JNA callback.
 *
 * The legacy backend is deliberate: the IDE's own system notifications use the
 * same notification center, and macOS refuses to mix a modern client with a
 * legacy one in the same bundle. The shim owns the center's delegate and
 * forwards notifications it did not create, so both paths keep working.
 *
 * Every native call runs on one daemon thread: the delivery ledger is
 * process-global state, and serializing show/close keeps a close from being
 * overtaken by an in-flight show (which would leave an unclickable banner).
 *
 * Limitations of the in-process model on macOS: the banner is attributed to the
 * host IDE bundle (the plugin has no bundle identity of its own) and cannot use
 * a custom icon. There is no alternate delivery backend: when the shim cannot
 * load or delivery fails, the notification is logged and skipped. Silently
 * re-posting through osascript would bypass the user's notification settings.
 */
internal class MacToastNotifier(
    private val libraryFactory: (MacNotifyCallback) -> MacNotifyLibrary? = MacShim::open,
    executor: Executor? = null,
) : DesktopNotifier,
    AutoCloseable {

    private val executor = executor ?: Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "deveco-mac-notify").apply { isDaemon = true }
    }

    private val lock = Any()

    @Volatile
    private var library: MacNotifyLibrary? = null

    /**
     * Notification key to the session it should reopen. Insertion ordered so the
     * oldest entry can be evicted when the ledger cap is hit; synchronized because
     * activation runs on the shim callback thread while notify/close run on the EDT.
     */
    private val targets = Collections.synchronizedMap(LinkedHashMap<String, AttentionTarget>())

    /** Keys that were actually delivered and may need removal. */
    private val delivered = ConcurrentHashMap.newKeySet<String>()

    private val callback = MacNotifyCallback { id, action, _, _ -> onActivated(id, action) }

    /** Seam for tests; production routes straight into [AttentionRouter]. */
    internal var dispatch: (AttentionTarget, AttentionAction) -> Unit = AttentionRouter::dispatch

    override fun notify(
        title: String,
        text: String,
        target: AttentionTarget?,
        event: AttentionEvent,
        choices: List<AttentionChoice>,
    ): Boolean {
        val key = notificationKey(target, event)
        if (target != null) {
            val evicted =
                synchronized(targets) {
                    targets[key] = target
                    // Completion/error notifications are never closed by the host,
                    // so the ledger is capped: drop the oldest, which also removes
                    // the delivered notification and its native entry.
                    val dropped = mutableListOf<String>()
                    while (targets.size > MAX_LIVE_TOASTS) {
                        val oldest = targets.keys.iterator()
                        if (!oldest.hasNext()) break
                        dropped += oldest.next()
                        oldest.remove()
                    }
                    dropped
                }
            evicted.forEach { close(it) }
        }
        val payload = macNotifyPayload(
            key = key,
            title = title,
            body = text,
            choices = choices,
        )
        // Resolving the shim extracts the dylib and loads JNA, so all native work
        // runs on the notifier's thread, never on the EDT.
        return runCatching {
            executor.execute {
                val lib = ensureLibrary()
                if (lib == null) {
                    // No alternate backend on purpose: re-posting via osascript
                    // would ignore the user's notification settings.
                    log.warn(
                        "attention ${deliveryContext(target, event)} backend=mac-shim " +
                            "result=skipped reason=unavailable",
                    )
                    if (target != null) targets.remove(key, target) else targets.remove(key)
                    return@execute
                }
                // The legacy backend has no notification-settings query: it either
                // delivers or macOS silently applies the user's settings.
                val handle = runCatching { lib.DevNotifyShow(payload) }.getOrElse { error ->
                    log.warn("attention ${deliveryContext(target, event)} backend=mac-shim show-threw", error)
                    0L
                }
                if (handle <= 0L) {
                    log.warn(
                        "attention ${deliveryContext(target, event)} backend=mac-shim result=failed " +
                            "error=" + runCatching { lib.DevNotifyLastError() }.getOrNull(),
                    )
                    if (target != null) targets.remove(key, target) else targets.remove(key)
                    return@execute
                }
                delivered.add(key)
                log.info(
                    "attention ${deliveryContext(target, event)} backend=mac-shim result=enqueued " +
                        "actions=${choices.size}",
                )
            }
            true
        }.getOrDefault(false)
    }

    override fun close(key: String) {
        val id = clampNotificationKey(key)
        targets.remove(id)
        delivered.remove(id)
        // Never resolve the shim here (close runs on the EDT) and never skip when
        // the library is not resolved yet: the notifier's single thread runs this
        // after any in-flight init/show, which is exactly the ordering that keeps
        // an answered request from leaving a live banner behind.
        runCatching { executor.execute { library?.let { lib -> runCatching { lib.DevNotifyClose(id) } } } }
    }

    override fun close() {
        runCatching {
            executor.execute {
                // Snapshot inside the task: a notify queued just before close has
                // not reached `delivered` yet when close() runs on the EDT.
                val ids = delivered.toList()
                targets.clear()
                delivered.clear()
                // Stop routing activations into a host that is going away: after a
                // plugin unload the JNA trampoline is freed while macOS still holds
                // the pointer, so a late click would land in unloaded code.
                library?.let { lib ->
                    runCatching { lib.DevNotifySetCallback(null, null) }
                    ids.forEach { id -> runCatching { lib.DevNotifyClose(id) } }
                    runCatching { lib.DevNotifyShutdown() }
                }
            }
        }
        (executor as? ExecutorService)?.shutdown()
    }

    private fun onActivated(id: String?, action: String?) {
        val key = id ?: return
        val identifier = action ?: MAC_ACTION_DEFAULT
        // Dismissals arrive for notifications the user swiped away.
        if (identifier == MAC_ACTION_DISMISS) {
            targets.remove(key)
            delivered.remove(key)
            log.info("mac notify dismissed id=$key")
            return
        }
        val parsed = macAction(identifier) ?: run {
            log.warn("mac notify activation ignored action=$identifier")
            return
        }
        val target = targets.remove(key) ?: return
        delivered.remove(key)
        log.info("mac notify activation action=${parsed::class.simpleName} session=${target.sessionId}")
        dispatch(target, parsed)
        // A click already dismisses the banner; remove the entry from Notification
        // Center too so an activated request does not linger there. The legacy
        // backend has no "remove on activation" flag, so close it explicitly.
        close(key)
    }

    /** Returns null when the shim is unusable for this delivery. */
    private fun ensureLibrary(): MacNotifyLibrary? {
        synchronized(lock) {
            library?.let { return it }
            val lib =
                runCatching { libraryFactory(callback) }
                    .onFailure { log.warn("mac notify shim unavailable", it) }
                    .getOrNull()
                    ?: return null
            // Register the callback regardless of how the library was resolved:
            // the factory may have pre-bound it, and a fake/alternate loader may not.
            runCatching { lib.DevNotifySetCallback(callback, null) }
            val code = runCatching { lib.DevNotifyInit(APP_NAME) }.getOrDefault(-1)
            if (code != 0) {
                log.warn(
                    "mac notify shim init failed code=$code error=" +
                        runCatching { lib.DevNotifyLastError() }.getOrNull(),
                )
                return null
            }
            library = lib
            return lib
        }
    }

    /** Loads the dylib beside the jars, retrying the jar copy if it cannot be used. */
    private object MacShim {
        fun open(callback: MacNotifyCallback): MacNotifyLibrary? {
            if (!SystemInfo.isMac) return null
            if (!prepareJna()) return null
            val resolved =
                resolveNativeLibrary(DYLIB_RESOURCE, DYLIB_NAME, "darwin") ?: run {
                    log.warn(
                        "mac notify shim not found plugin=${shortPath(pluginDirectoryFromDescriptor()?.toString())} " +
                            "codeSource=${codeSourceLocation()?.toString()?.substringAfterLast('/') ?: "none"}",
                    )
                    log.debug(
                        "mac notify shim lookup plugin=${pluginDirectoryFromDescriptor()} " +
                            "codeSource=${codeSourceLocation()}",
                    )
                    return null
                }
            fun load(candidate: ResolvedNativeLibrary): MacNotifyLibrary? = runCatching {
                Native.load(
                    candidate.path.toString(),
                    MacNotifyLibrary::class.java,
                    mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"),
                )
            }.onFailure {
                log.warn(
                    "mac notify shim load failed source=${candidate.source.label} " +
                        "path=${shortPath(candidate.path.toString())}",
                    it,
                )
            }.getOrNull()

            var effective = resolved
            var retried = false
            val lib =
                run {
                    val primary = load(resolved)
                    if (primary != null && macApiSupported(primary)) return@run primary
                    if (resolved.source == NativeLibrarySource.PLUGIN_LOOSE) {
                        retried = true
                        log.warn(
                            "mac notify shim unusable source=${resolved.source.label} reason=" +
                                (if (primary == null) "load-failed" else "abi-mismatch") +
                                "; retrying jar fallback",
                        )
                        bundledNativeLibrary(DYLIB_RESOURCE, DYLIB_NAME, "darwin")?.let { path ->
                            effective = ResolvedNativeLibrary(path, NativeLibrarySource.PLUGIN_JAR)
                            load(effective)?.takeIf { macApiSupported(it) }
                        }
                    } else {
                        null
                    }
                }
            if (lib == null) {
                log.warn(
                    if (retried) {
                        "mac notify shim unavailable after fallback; notification backend disabled"
                    } else {
                        "mac notify shim unavailable; notification backend disabled"
                    },
                )
                return null
            }
            log.info("mac notify shim source=${effective.source.label} path=${shortPath(effective.path.toString())}")
            log.debug("mac notify shim effective source=${effective.source.label} path=${effective.path}")
            lib.DevNotifySetCallback(callback, null)
            return lib
        }

        /**
         * JNA comes from the platform, whose native dispatcher lives in
         * `lib/jna/<arch>` and is excluded from `java.library.path` by
         * `-Djna.nosys=true`. Point JNA's boot path at it before the first
         * Native call.
         */
        private fun prepareJna(): Boolean {
            if (jnaPrepared) return true
            synchronized(this) {
                if (jnaPrepared) return true
                val dir = platformJnaDir() ?: extractJnaDispatch() ?: return false
                val existing = System.getProperty("jna.boot.library.path")
                System.setProperty(
                    "jna.boot.library.path",
                    if (existing.isNullOrBlank()) dir.toString() else "$existing:$dir",
                )
                System.setProperty("jna.nosys", "true")
                jnaPrepared = true
                return true
            }
        }

        private fun platformJnaDir(): Path? {
            val home = runCatching { PathManager.getHomePath() }.getOrNull() ?: return null
            val arch = if (isArm()) "aarch64" else "amd64"
            return Path.of(home, "lib", "jna", arch).takeIf { Files.isDirectory(it) }
        }

        private fun extractJnaDispatch(): Path? = runCatching {
            val arch = if (isArm()) "aarch64" else "x86-64"
            val bytes =
                MacToastNotifier::class.java
                    .getResourceAsStream("/com/sun/jna/darwin-$arch/libjnidispatch.jnilib")
                    ?.use { it.readBytes() }
                    ?: return null
            val dir = nativeCacheRoot().resolve("jna")
            Files.createDirectories(dir)
            Files.write(dir.resolve("libjnidispatch.jnilib"), bytes)
            dir
        }.getOrNull()

        private fun isArm(): Boolean = System.getProperty("os.arch").lowercase() in setOf("aarch64", "arm64")

        @Volatile
        private var jnaPrepared = false
    }
}
