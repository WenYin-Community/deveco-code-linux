package org.deveco.code.attention

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private val log = logger<ShimToast>()

/** One activation delivered by the shim: the button arguments plus typed text. */
internal data class ActivatedToast(val arguments: String, val input: String)

/**
 * The surface the notifier needs from the native shim. Tests and fakes
 * implement this without touching the notifier.
 */
internal interface ToastSink {
    fun show(
        xml: String,
        tag: String,
        key: String,
        onActivated: (ActivatedToast) -> Unit,
        onFailure: () -> Unit,
    ): Boolean

    fun close(key: String)

    fun closeAll()
}

/**
 * JNA binding for `notify_shim.dll`.
 *
 * The DLL ships beside the plugin jars at `native/win32-x64/notify_shim.dll`;
 * the copy embedded in the plugin jar is extracted to a content-addressed cache
 * when the loose file is missing or cannot be loaded. All WinRT calls run on one
 * daemon thread: IDE threads can be STA, and WinRT must not be initialized from
 * the EDT.
 */
internal class ShimToast internal constructor(
    private val library: ShimLibrary,
    private val executor: ExecutorService,
    private val stallMs: Long = STALL_MS,
) : ToastSink,
    AutoCloseable {

    private class Pending(val handle: Long, val id: Long, val user: Memory)

    // Only the shim's single thread touches pending/retired (show, close and
    // closeAll all enqueue there), so insertion order is free to keep for the
    // cap. `activations` is read by the WinRT callback thread: keep it concurrent.
    private val pending = LinkedHashMap<String, Pending>()

    // A click can race a close: the native handler releases its lock before it
    // reads `user`, so the pointer block must outlive the handle. Entries are
    // only added after DevNotifyClose and the oldest are dropped once the cap is
    // reached, which turns a use-after-free into a bounded leak.
    private val retired = LinkedHashMap<Long, Memory>()
    private val activations = ConcurrentHashMap<Long, (ActivatedToast) -> Unit>()
    private val nextId = AtomicLong(1)
    private val inFlight = AtomicInteger()

    @Volatile
    private var startedAt = 0L

    // Set when DevNotifyInit failed; every later show is rejected so the
    // notifier reports a failed delivery instead of a silent no-op. Internal for
    // tests: the real value is set by open() on the shim thread.
    @Volatile
    internal var initFailed = false

    private val callback =
        object : NotifyCallback {
            override fun invoke(arguments: Pointer?, input: Pointer?, user: Pointer?) {
                runCatching {
                    val id = user?.getLong(0) ?: return
                    activations[id]?.invoke(ActivatedToast(readUtf8(arguments), readUtf8(input)))
                }.onFailure { log.warn("toast activation failed", it) }
            }
        }

    override fun show(
        xml: String,
        tag: String,
        key: String,
        onActivated: (ActivatedToast) -> Unit,
        onFailure: () -> Unit,
    ): Boolean {
        if (stalled()) {
            // A previous WinRT call has not returned within stallMs. Queueing
            // behind it would delay this notification (and every later one), so
            // reject the enqueue: false makes the notifier log one failed
            // delivery instead of "enqueued" followed by "failed".
            log.warn("toast shim stalled for ${stallMs}ms; dropping this toast")
            return false
        }
        if (initFailed) {
            // The shim thread's init already failed: no later show can succeed.
            log.warn("toast shim show skipped: init failed")
            return false
        }
        val id = nextId.getAndIncrement()
        // The pointer carries the callback id back to us; it must outlive the call,
        // so the Memory is stored until retire()/closeAll().
        val user = Memory(Native.POINTER_SIZE.toLong()).apply { setLong(0, id) }
        activations[id] = onActivated
        return runCatching {
            executor.execute {
                inFlight.incrementAndGet()
                startedAt = System.currentTimeMillis()
                try {
                    if (initFailed) {
                        // Only the first show can land here: it may be queued
                        // before the init task finishes, so the synchronous check
                        // above cannot see the flag yet.
                        activations.remove(id)
                        log.warn("toast shim show skipped: init failed after enqueue")
                        onFailure()
                        return@execute
                    }
                    // The app's notification setting is read here, on the shim
                    // thread: WinRT must not be initialized from the EDT, and the
                    // check must stay live so re-enabling notifications recovers
                    // without a restart. A muted app is a user setting, not a
                    // shim failure, so no onFailure() here.
                    val setting = runCatching { library.DevNotifySetting() }.getOrDefault(-1)
                    if (setting > 0) {
                        activations.remove(id)
                        log.warn("toast shim show skipped: notifications disabled setting=$setting")
                        return@execute
                    }
                    try {
                        // close() removes the tag from the Action Center, so the
                        // previous entry must be retired BEFORE the replacement is
                        // shown; doing it afterwards would delete the new toast.
                        pending.remove(key)?.let(::retire)
                        // Completion/error toasts are never closed by the host, so
                        // the ledger is capped: drop the oldest before adding the
                        // new entry, which also closes its native handler.
                        while (pending.size >= MAX_LIVE_TOASTS) evictOldest()
                        val handle = library.DevNotifyShow(utf8(xml), utf8(tag), callback, user)
                        if (handle <= 0) {
                            activations.remove(id)
                            log.warn("toast shim show failed: ${lastError()}")
                            onFailure()
                            return@execute
                        }
                        pending[key] = Pending(handle, id, user)
                    } catch (t: Throwable) {
                        activations.remove(id)
                        log.warn("toast shim show threw", t)
                        onFailure()
                    }
                } finally {
                    inFlight.decrementAndGet()
                }
            }
            true
        }.getOrDefault(false)
    }

    /** True when the single shim thread has been busy for longer than [stallMs]. */
    private fun stalled(): Boolean {
        if (inFlight.get() == 0) return false
        val started = startedAt
        return started != 0L && System.currentTimeMillis() - started > stallMs
    }

    override fun close(key: String) {
        runCatching {
            executor.execute { pending.remove(key)?.let(::retire) }
        }
    }

    override fun closeAll() {
        runCatching {
            executor.execute {
                pending.values.forEach { runCatching { retire(it) } }
                pending.clear()
                activations.clear()
                // `retired` is deliberately kept: a WinRT callback may still hold
                // the pointer after its handler was revoked, and clearing here
                // would turn that into a use-after-free at shutdown.
            }
        }
    }

    override fun close() {
        closeAll()
        runCatching { executor.shutdown() }
    }

    private fun retire(entry: Pending) {
        runCatching { library.DevNotifyClose(entry.handle) }
        retired[entry.id] = entry.user
        // Bounded like the live ledger: a click can only race a close that just
        // happened, so the oldest pointer blocks are safe to drop.
        while (retired.size > MAX_LIVE_TOASTS) {
            val oldest = retired.keys.iterator()
            oldest.next()
            oldest.remove()
        }
        activations.remove(entry.id)
    }

    /** Drops the oldest live toast; [retire] closes it so the native entry goes too. */
    private fun evictOldest() {
        val oldest = pending.entries.firstOrNull() ?: return
        pending.remove(oldest.key)
        log.info("toast ledger full; evicting key=${oldest.key}")
        retire(oldest.value)
    }

    private fun lastError(): String = readUtf8(library.DevNotifyLastError())

    // Native exports are CamelCase by ABI; ktlint's function-naming rule would
    // otherwise force lowercase Kotlin names that JNA could not resolve.
    @Suppress("ktlint:standard:function-naming")
    internal interface ShimLibrary : Library {
        fun DevNotifyInit(aumidUtf8: Pointer): Int

        fun DevNotifyShow(xmlUtf8: Pointer, tagUtf8: Pointer, callback: NotifyCallback, user: Pointer?): Long

        fun DevNotifyClose(handle: Long): Int

        fun DevNotifySetting(): Int

        fun DevNotifyApiVersion(): Int

        fun DevNotifyLastError(): Pointer?
    }

    internal interface NotifyCallback : Callback {
        fun invoke(arguments: Pointer?, input: Pointer?, user: Pointer?)
    }

    companion object {
        private const val STALL_MS = 10_000L
        private const val DLL_NAME = "notify_shim.dll"
        private const val DLL_RESOURCE = "/native/win32-x64/notify_shim.dll"

        // Header contract (native/notify/include/notify_shim.h): bump for a
        // breaking change; additive exports do not need a new version.
        private const val DEV_NOTIFY_API_VERSION = 2

        fun available(isWindows: Boolean, is64Bit: Boolean): Boolean = isWindows && is64Bit

        /**
         * A DLL built for another ABI must not be called: JNA resolves methods
         * lazily, so a missing version symbol only shows up as a failed toast and
         * a silent failure. Older libraries fail here instead.
         */
        internal fun apiSupported(library: ShimLibrary): Boolean =
            runCatching { library.DevNotifyApiVersion() == DEV_NOTIFY_API_VERSION }.getOrDefault(false)

        internal fun mergeJnaBootPath(existing: String?, dir: Path): String =
            if (existing.isNullOrBlank()) dir.toString() else "$existing;$dir"

        /**
         * JNA classes come from the platform (parent-first), but the platform's
         * `java.library.path` does not include its own `lib/jna/<arch>` folder.
         * Without this, `Native.<clinit>` fails with "Unable to locate JNA native
         * support library" and the shim silently fails.
         * Must run before the first JNA class is touched.
         */
        private fun prepareJna(): Boolean {
            if (jnaPrepared) return true
            synchronized(this) {
                if (jnaPrepared) return true
                val dir = platformJnaDir() ?: extractJnaDispatch()
                if (dir == null) {
                    log.warn("toast shim jna dispatch library not found")
                    return false
                }
                System.setProperty(
                    "jna.boot.library.path",
                    mergeJnaBootPath(System.getProperty("jna.boot.library.path"), dir),
                )
                System.setProperty("jna.nosys", "true")
                jnaPrepared = true
                log.info("toast shim jna boot path=$dir")
                return true
            }
        }

        private fun platformJnaDir(): Path? {
            val home = runCatching { PathManager.getHomePath() }.getOrNull() ?: return null
            return Path.of(home, "lib", "jna", jnaArch()).takeIf { Files.isDirectory(it) }
        }

        private fun jnaArch(): String =
            if (System.getProperty("os.arch").lowercase() in setOf("aarch64", "arm64")) "aarch64" else "amd64"

        private fun extractJnaDispatch(): Path? = runCatching {
            // JNA's own resource layout, unrelated to our native/notify dist naming.
            val resourceArch = if (jnaArch() == "amd64") "win32-x86-64" else "win32-aarch64"
            val bytes =
                ShimToast::class.java
                    .getResourceAsStream("/com/sun/jna/$resourceArch/jnidispatch.dll")
                    ?.use { it.readBytes() }
                    ?: return null
            val dir = nativeCacheRoot().resolve("jna")
            Files.createDirectories(dir)
            Files.write(dir.resolve("jnidispatch.dll"), bytes)
            dir
        }.getOrNull()

        // Double-checked by prepareJna: written under the companion lock, read on
        // the fast path without it, so the write must be volatile to publish the
        // system properties set before it.
        @Volatile
        private var jnaPrepared = false

        /** Returns null when the shim cannot be used; callers must fall back. */
        fun open(
            identity: () -> Unit = { WindowsToastIdentity.ensure() },
            // Test seam; production tries the loose file, then the jar copy.
            resolveLibrary: () -> ResolvedNativeLibrary? = {
                resolveNativeLibrary(DLL_RESOURCE, DLL_NAME, "win32-x64")
            },
        ): ShimToast? {
            if (!available(SystemInfo.isWindows, SystemInfo.is64Bit)) return null
            return runCatching {
                if (!prepareJna()) return null
                val resolved =
                    resolveLibrary() ?: run {
                        log.warn(
                            "toast shim not found plugin=${shortPath(pluginDirectoryFromDescriptor()?.toString())} " +
                                "codeSource=${codeSourceLocation()?.toString()?.substringAfterLast('/') ?: "none"}",
                        )
                        log.debug(
                            "toast shim lookup plugin=${pluginDirectoryFromDescriptor()} " +
                                "codeSource=${codeSourceLocation()}",
                        )
                        return null
                    }
                fun load(candidate: ResolvedNativeLibrary): ShimLibrary? =
                    runCatching { Native.load(candidate.path.toString(), ShimLibrary::class.java) }
                        .onFailure {
                            log.warn(
                                "toast shim load failed source=${candidate.source.label} " +
                                    "path=${shortPath(candidate.path.toString())}",
                                it,
                            )
                        }
                        .getOrNull()

                var effective = resolved
                var retried = false
                val library =
                    run {
                        val primary = load(resolved)
                        if (primary != null && apiSupported(primary)) return@run primary
                        if (resolved.source == NativeLibrarySource.PLUGIN_LOOSE) {
                            // The loose file exists but cannot be used: a
                            // repackaged or policy-blocked install may still
                            // carry a valid copy inside the plugin jar.
                            retried = true
                            log.warn(
                                "toast shim unusable source=${resolved.source.label} reason=" +
                                    (if (primary == null) "load-failed" else "abi-mismatch") +
                                    "; retrying jar fallback",
                            )
                            bundledNativeLibrary(DLL_RESOURCE, DLL_NAME, "win32-x64")?.let { path ->
                                effective = ResolvedNativeLibrary(path, NativeLibrarySource.PLUGIN_JAR)
                                load(effective)?.takeIf { apiSupported(it) }
                            }
                        } else {
                            null
                        }
                    }
                if (library == null) {
                    log.warn(
                        if (retried) {
                            "toast shim unavailable after fallback; toast backend disabled"
                        } else {
                            "toast shim unavailable; toast backend disabled"
                        },
                    )
                    return null
                }
                log.info("toast shim source=${effective.source.label} path=${shortPath(effective.path.toString())}")
                log.debug("toast shim effective source=${effective.source.label} path=${effective.path}")
                val executor =
                    Executors.newSingleThreadExecutor { runnable ->
                        Thread(runnable, "deveco-toast-shim").apply { isDaemon = true }
                    }
                ShimToast(library, executor).also { toast ->
                    executor.execute {
                        // Identity first: the toast center rejects an unregistered
                        // AUMID even though the DLL only calls CreateToastNotifier.
                        // Injected so tests can bind the DLL without writing HKCU or
                        // deleting the Start Menu shortcut.
                        runCatching { identity() }
                            .onFailure { log.warn("windows toast identity registration failed", it) }
                        // A non-zero init means WinRT will not deliver anything;
                        // later shows are rejected so the host reports a failure.
                        val code = runCatching { library.DevNotifyInit(utf8(NOTIFIER_AUMID)) }.getOrDefault(-1)
                        if (code != 0) {
                            log.warn("toast shim init failed code=$code")
                            toast.initFailed = true
                        }
                    }
                }
            }.onFailure { log.warn("toast shim unavailable", it) }.getOrNull()
        }
    }
}

private fun utf8(value: String): Memory {
    val bytes = value.toByteArray(Charsets.UTF_8)
    return Memory(bytes.size + 1L).apply {
        write(0, bytes, 0, bytes.size)
        setByte(bytes.size.toLong(), 0)
    }
}

private fun readUtf8(pointer: Pointer?): String = pointer?.getString(0, "UTF-8") ?: ""
