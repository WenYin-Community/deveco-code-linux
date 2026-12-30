package org.deveco.code.session.ledger

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class LedgerEvent(
    val type: String,
    val sequence: Long = 0,
    val branchId: String? = null,
    val parentBranchId: String? = null,
    val forkSequence: Long? = null,
    val excludedTurnIds: Set<String>? = null,
    val messageId: String? = null,
    val transactionId: String? = null,
    val callId: String? = null,
    val turnId: String? = null,
    val captureAdapter: String? = null,
    val role: FileMutationRole? = null,
    val pending: List<PendingFileRecord>? = null,
    val mutation: FileMutationRecord? = null,
)

internal data class FileContentVersion(
    val exists: Boolean,
    val bytes: ByteArray?,
    val versionId: String,
    val unavailableReason: FileLedgerNoticeReason? = null,
)

internal sealed interface FileSnapshotResult {
    data class Ready(val version: FileContentVersion) : FileSnapshotResult
    data class Failed(val reason: FileLedgerNoticeReason) : FileSnapshotResult
}

internal class FileLedgerStore(
    private val sessionDirectory: Path,
    private val maxFileBytes: Long,
    private val sessionQuotaBytes: Long,
    private val remoteVersion: ((String) -> ByteArray?)?,
) {
    constructor(sessionDirectory: Path, maxFileBytes: Long, sessionQuotaBytes: Long) :
        this(sessionDirectory, maxFileBytes, sessionQuotaBytes, null)

    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val journal: Path = sessionDirectory.resolve("journal.jsonl")
    private val versions: Path = sessionDirectory.resolve("versions")
    private val remoteReadFailures = ConcurrentHashMap<String, FileLedgerNoticeReason>()
    private val eventCacheLock = Any()
    private var cachedEvents: List<LedgerEvent>? = null
    private var cachedJournalSize = -1L
    private var cachedJournalModified = -1L
    private var cachedMaxSequence = 0L
    private var storedBytes = 0L
    private var storedBytesStamp: VersionDirectoryStamp? = null
    private var storedBytesAnchor: String? = null

    private data class VersionDirectoryStamp(val fileKey: Any?, val modified: FileTime)

    fun readEvents(): List<LedgerEvent> {
        val stamp = journalStamp()
        synchronized(eventCacheLock) {
            cachedEvents?.let { cached ->
                if (cachedJournalSize == stamp.first && cachedJournalModified == stamp.second) return cached
            }
        }
        val loaded = if (stamp.first < 0) emptyList() else parseJournal()
        synchronized(eventCacheLock) {
            if (journalStamp() == stamp) {
                cachedEvents = loaded
                cachedJournalSize = stamp.first
                cachedJournalModified = stamp.second
                cachedMaxSequence = loaded.maxOfOrNull(::sequenceOf) ?: 0L
            }
        }
        return loaded
    }

    fun maxSequence(): Long {
        val stamp = journalStamp()
        synchronized(eventCacheLock) {
            if (cachedEvents != null &&
                cachedJournalSize == stamp.first &&
                cachedJournalModified == stamp.second
            ) {
                return cachedMaxSequence
            }
        }
        return readEvents().maxOfOrNull(::sequenceOf) ?: 0L
    }

    fun releaseMemory() {
        synchronized(eventCacheLock) {
            cachedEvents = null
            cachedJournalSize = -1L
            cachedJournalModified = -1L
            cachedMaxSequence = 0L
        }
        remoteReadFailures.clear()
    }

    private fun parseJournal(): List<LedgerEvent> =
        Files.readAllLines(journal, StandardCharsets.UTF_8).mapNotNull { line ->
            if (line.isBlank()) null else runCatching { gson.fromJson(line, LedgerEvent::class.java) }.getOrNull()
        }

    @Synchronized
    fun append(event: LedgerEvent): Long {
        Files.createDirectories(sessionDirectory)
        val preStamp = journalStamp()
        val cachedBefore = synchronized(eventCacheLock) {
            cachedEvents?.takeIf {
                cachedJournalSize == preStamp.first && cachedJournalModified == preStamp.second
            }
        }
        val bytes = (gson.toJson(event) + "\n").toByteArray(StandardCharsets.UTF_8)
        appendBytes(bytes)
        val postStamp = journalStamp()
        synchronized(eventCacheLock) {
            if (cachedBefore != null &&
                postStamp.first == preStamp.first.coerceAtLeast(0L) + bytes.size
            ) {
                cachedEvents = cachedBefore + event
                cachedJournalSize = postStamp.first
                cachedJournalModified = postStamp.second
                cachedMaxSequence = maxOf(cachedMaxSequence, sequenceOf(event))
            } else {
                cachedEvents = null
            }
        }
        return event.sequence
    }

    @Synchronized
    fun appendAll(events: List<LedgerEvent>) {
        if (events.isEmpty()) return
        Files.createDirectories(sessionDirectory)
        val addition = events.joinToString("") { gson.toJson(it) + "\n" }.toByteArray(StandardCharsets.UTF_8)
        val preStamp = journalStamp()
        val cachedBefore = synchronized(eventCacheLock) {
            cachedEvents?.takeIf {
                cachedJournalSize == preStamp.first && cachedJournalModified == preStamp.second
            }
        }
        if (events.size == 1) {
            appendBytes(addition)
            updateAfterAppend(events, cachedBefore, preStamp, addition.size)
            return
        }
        val existing = if (Files.isRegularFile(journal)) Files.readAllBytes(journal) else ByteArray(0)
        val temporary = sessionDirectory.resolve(".journal-${UUID.randomUUID()}.tmp")
        try {
            FileChannel.open(
                temporary,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { channel ->
                var buffer = ByteBuffer.wrap(existing + addition)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temporary, journal, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, journal, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
        updateAfterAppend(events, cachedBefore, preStamp, addition.size)
    }

    private fun updateAfterAppend(
        events: List<LedgerEvent>,
        cachedBefore: List<LedgerEvent>?,
        preStamp: Pair<Long, Long>,
        addedBytes: Int,
    ) {
        val postStamp = journalStamp()
        synchronized(eventCacheLock) {
            if (cachedBefore != null &&
                postStamp.first == preStamp.first.coerceAtLeast(0L) + addedBytes
            ) {
                cachedEvents = cachedBefore + events
                cachedJournalSize = postStamp.first
                cachedJournalModified = postStamp.second
                cachedMaxSequence = maxOf(cachedMaxSequence, events.maxOfOrNull(::sequenceOf) ?: 0L)
            } else {
                cachedEvents = null
            }
        }
    }

    private fun appendBytes(bytes: ByteArray) {
        FileChannel.open(
            journal,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
        ).use { channel ->
            var buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
    }

    fun readVersion(versionId: String): FileContentVersion = readVersion(versionId, allowRemote = true)

    fun readVersionLocal(versionId: String): FileContentVersion = readVersion(versionId, allowRemote = false)

    private fun readVersion(versionId: String, allowRemote: Boolean): FileContentVersion {
        if (versionId == MISSING_FILE_VERSION) return FileContentVersion(false, null, versionId)
        if (!VERSION_ID.matches(versionId)) return FileContentVersion(false, null, versionId)
        val file = versionFile(versionId)
        if (Files.isRegularFile(file)) {
            val bytes = Files.readAllBytes(file)
            if (sha256(bytes) == versionId) {
                remoteReadFailures.remove(versionId)
                return FileContentVersion(true, bytes, versionId)
            }
        }
        if (!allowRemote) {
            return FileContentVersion(
                false,
                null,
                versionId,
                remoteReadFailures[versionId],
            )
        }
        val remote = readRemoteVersion(versionId)
        return FileContentVersion(
            remote.bytes != null,
            remote.bytes,
            versionId,
            remote.failure,
        )
    }

    fun hasVersion(versionId: String): Boolean = versionId == MISSING_FILE_VERSION || readVersion(versionId).exists

    fun snapshot(path: Path): FileContentVersion? =
        (snapshot(path, persist = false) as? FileSnapshotResult.Ready)?.version

    fun snapshotResult(path: Path): FileSnapshotResult = snapshot(path, persist = true)

    private fun snapshot(path: Path, persist: Boolean): FileSnapshotResult = runCatching {
        if (!hasSafeComponents(path)) return FileSnapshotResult.Failed(FileLedgerNoticeReason.UNSAFE_PATH)
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return FileSnapshotResult.Ready(FileContentVersion(false, null, MISSING_FILE_VERSION))
        }
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) {
            return FileSnapshotResult.Failed(FileLedgerNoticeReason.UNSAFE_PATH)
        }
        val size = Files.size(path)
        if (size > maxFileBytes) {
            return FileSnapshotResult.Failed(FileLedgerNoticeReason.FILE_TOO_LARGE)
        }
        val bytes = Files.readAllBytes(path)
        if (!persist) {
            return FileSnapshotResult.Ready(FileContentVersion(true, bytes, sha256(bytes)))
        }
        val versionId = storeVersion(bytes)
            ?: return FileSnapshotResult.Failed(FileLedgerNoticeReason.SESSION_QUOTA)
        val version = readVersion(versionId)
        if (!hasVersion(versionId)) {
            FileSnapshotResult.Failed(FileLedgerNoticeReason.IO_FAILURE)
        } else {
            FileSnapshotResult.Ready(version)
        }
    }.getOrElse { FileSnapshotResult.Failed(FileLedgerNoticeReason.IO_FAILURE) }

    @Synchronized
    fun storeVersion(bytes: ByteArray): String? {
        if (bytes.size > maxFileBytes) return null
        val versionId = sha256(bytes)
        val target = versionFile(versionId)
        if (Files.isRegularFile(target)) return versionId
        val occupied = storedBytes()
        if (occupied + bytes.size > sessionQuotaBytes) return null
        Files.createDirectories(versions)
        val temporary = versions.resolve(".$versionId.tmp-${UUID.randomUUID()}")
        try {
            Files.write(temporary, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                Files.deleteIfExists(temporary)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
        storedBytes = occupied + bytes.size
        storedBytesStamp = versionDirectoryStamp()
        storedBytesAnchor = versionId
        return versionId
    }

    fun hasSafeComponents(path: Path): Boolean {
        val absolute = path.toAbsolutePath().normalize()
        var current = absolute.root
        for (part in absolute) {
            current = current.resolve(part)
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) continue
            if (Files.isSymbolicLink(current)) return false
        }
        return true
    }

    private fun versionFile(versionId: String): Path = versions.resolve(versionId)

    private fun readRemoteVersion(versionId: String): RemoteVersionRead {
        val source = remoteVersion ?: return RemoteVersionRead()
        val bytes = runCatching { source(versionId) }.getOrNull() ?: return RemoteVersionRead()
        if (bytes.size > maxFileBytes || sha256(bytes) != versionId) return RemoteVersionRead()
        val stored = runCatching { storeVersion(bytes) }.getOrElse {
            remoteReadFailures[versionId] = FileLedgerNoticeReason.IO_FAILURE
            return RemoteVersionRead(failure = FileLedgerNoticeReason.IO_FAILURE)
        } ?: run {
            remoteReadFailures[versionId] = FileLedgerNoticeReason.SESSION_QUOTA
            return RemoteVersionRead(failure = FileLedgerNoticeReason.SESSION_QUOTA)
        }
        remoteReadFailures.remove(stored)
        return RemoteVersionRead(bytes = bytes)
    }

    private data class RemoteVersionRead(val bytes: ByteArray? = null, val failure: FileLedgerNoticeReason? = null)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun storedBytes(): Long {
        val stamp = versionDirectoryStamp()
        val anchorPresent = storedBytesAnchor?.let { Files.isRegularFile(versions.resolve(it)) }
            ?: (storedBytes == 0L)
        if (stamp == storedBytesStamp && anchorPresent) return storedBytes
        val bytes = if (stamp == null) {
            0L
        } else {
            var anchor: String? = null
            Files.list(versions).use { entries ->
                entries.filter { Files.isRegularFile(it) && !it.fileName.toString().startsWith(".") }
                    .mapToLong { file ->
                        val name = file.fileName.toString()
                        if (VERSION_ID.matches(name)) anchor = name
                        Files.size(file)
                    }
                    .sum()
            }.also { storedBytesAnchor = anchor }
        }
        storedBytes = bytes
        storedBytesStamp = stamp
        return bytes
    }

    private fun versionDirectoryStamp(): VersionDirectoryStamp? {
        if (!Files.isDirectory(versions)) return null
        val attributes = runCatching {
            Files.readAttributes(versions, BasicFileAttributes::class.java)
        }.getOrNull() ?: return null
        return VersionDirectoryStamp(attributes.fileKey(), attributes.lastModifiedTime())
    }

    private fun journalStamp(): Pair<Long, Long> {
        if (!Files.isRegularFile(journal)) return -1L to -1L
        return runCatching {
            Files.size(journal) to Files.getLastModifiedTime(journal).toMillis()
        }.getOrDefault(-1L to -1L)
    }

    private fun sequenceOf(event: LedgerEvent): Long = maxOf(event.sequence, event.mutation?.sequence ?: 0L)

    private companion object {
        val VERSION_ID = Regex("^[a-f0-9]{64}$")
    }
}
