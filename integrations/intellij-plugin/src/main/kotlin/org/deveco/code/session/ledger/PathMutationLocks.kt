package org.deveco.code.session.ledger

import org.deveco.code.util.PluginStateFiles
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal object FileCaptureRoot {
    fun resolve(): Path {
        val configured = System.getProperty("deveco.fileCaptureRoot") ?: System.getenv("DEVECO_FILE_CAPTURE_ROOT")
        return (
            configured?.takeIf { it.isNotBlank() }?.let(Path::of)
                ?: PluginStateFiles.globalPath("file-capture")
            )
            .toAbsolutePath()
            .normalize()
    }
}

internal class LedgerPathLocked(val pathRaw: String) :
    IllegalStateException("Another file operation holds the lock for $pathRaw")

internal class RetainedEditOperation {
    @Volatile
    private var locks: AutoCloseable? = null

    @Volatile
    private var operationId: String? = null

    @Synchronized
    fun retain(locks: AutoCloseable?, operationId: String?) {
        if (locks == null && operationId == null) return
        if (this.locks !== locks) {
            this.locks?.close()
        }
        this.locks = locks
        this.operationId = operationId
    }

    @Synchronized
    fun complete(resolve: (String) -> Unit) {
        val id = operationId
        operationId = null
        release()
        id?.let(resolve)
    }

    @Synchronized
    fun release() {
        val held = locks
        locks = null
        operationId = null
        held?.close()
    }
}

/**
 * Shared by the plugin and the bundled CLI. Directory creation is atomic on
 * every supported filesystem, including Windows and network-mounted projects.
 */
internal object PathMutationLocks {
    private const val WAIT_MILLIS = 15_000L
    private const val POLL_MILLIS = 20L
    private val active = ThreadLocal.withInitial { ArrayList<LockState>() }

    internal class HeldLock internal constructor(private val state: LockState?) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (state == null || !closed.compareAndSet(false, true)) return
            state.close()
            val stack = active.get()
            if (stack.remove(state) && stack.isEmpty()) active.remove()
        }
    }

    fun hold(paths: Collection<Path>): HeldLock {
        val locks = paths.map { normalizeKey(it) to it.toString() }.distinctBy { it.first }.sortedBy { it.first }
        val stack = active.get()
        val parent = stack.lastOrNull { !it.closed }
        if (parent != null) {
            if (locks.any { (key, _) -> key !in parent.keys }) {
                throw IllegalStateException("Nested path locks must be a subset of the held locks")
            }
            return HeldLock(null)
        }
        val acquired = ArrayList<LockHandle>()
        try {
            for ((key, raw) in locks) acquired += acquire(key, raw)
            val state = LockState(locks.mapTo(HashSet()) { it.first }, acquired)
            stack += state
            return HeldLock(state)
        } catch (failure: Throwable) {
            acquired.asReversed().forEach(LockHandle::close)
            throw failure
        }
    }

    fun <T> withLocks(paths: Collection<Path>, action: () -> T): T = hold(paths).use { action() }

    private fun acquire(key: String, raw: String): LockHandle {
        val directory = FileCaptureRoot.resolve().resolve("locks").resolve(key)
        Files.createDirectories(directory.parent)
        val waitMillis = System.getProperty("deveco.fileLockWaitMillis")?.toLongOrNull() ?: WAIT_MILLIS
        val deadline = System.nanoTime() + waitMillis * 1_000_000L
        while (true) {
            try {
                Files.createDirectory(directory)
                val owner = directory.resolve("owner")
                Files.writeString(
                    owner,
                    "${ProcessHandle.current().pid()}:${System.currentTimeMillis()}",
                    StandardCharsets.UTF_8,
                )
                return LockHandle(directory, owner)
            } catch (_: FileAlreadyExistsException) {
                if (clearStale(directory)) continue
                if (System.nanoTime() >= deadline) throw LedgerPathLocked(raw)
                try {
                    Thread.sleep(POLL_MILLIS)
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw LedgerPathLocked(raw).also { it.initCause(failure) }
                }
            }
        }
    }

    private fun clearStale(directory: Path): Boolean {
        val owner = directory.resolve("owner")
        val state = runCatching {
            val parts = Files.readString(owner, StandardCharsets.UTF_8).split(':')
            parts[0].toLong() to parts[1].toLong()
        }.getOrNull()
        val stale = if (state == null) {
            runCatching { Files.getLastModifiedTime(directory).toMillis() }.getOrDefault(0L) <
                System.currentTimeMillis() - 30_000L
        } else {
            val alive = ProcessHandle.of(state.first).map { it.isAlive }.orElse(false)
            !alive
        }
        if (!stale) return false
        val staleDirectory = directory.resolveSibling("${directory.fileName}.stale-${UUID.randomUUID()}")
        if (!runCatching { Files.deleteIfExists(owner) }.isSuccess) return false
        try {
            try {
                Files.move(directory, staleDirectory, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(directory, staleDirectory)
            }
        } catch (_: IOException) {
            return false
        }
        runCatching { Files.deleteIfExists(staleDirectory.resolve("owner")) }
        return runCatching { Files.delete(staleDirectory) }.isSuccess
    }

    internal class LockState(val keys: Set<String>, private val acquired: List<LockHandle>) {
        @Volatile
        var closed = false

        @Synchronized
        fun close() {
            if (closed) return
            closed = true
            acquired.asReversed().forEach(LockHandle::close)
        }
    }

    internal fun normalizeKey(path: Path): String {
        var raw = path.toAbsolutePath().normalize().toString().replace('\\', '/').trimEnd('/')
        if (File.separatorChar == '\\') raw = raw.lowercase(Locale.ROOT)
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    internal data class LockHandle(val directory: Path, val owner: Path) : AutoCloseable {
        override fun close() {
            runCatching { Files.deleteIfExists(owner) }
            runCatching { Files.delete(directory) }
        }
    }
}
