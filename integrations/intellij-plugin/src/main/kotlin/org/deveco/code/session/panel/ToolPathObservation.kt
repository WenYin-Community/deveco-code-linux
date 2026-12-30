package org.deveco.code.session.panel

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal enum class ToolPathHintKind {
    DECLARED,
    COMMAND,
}

internal data class ToolPathHint(val path: String, val kind: ToolPathHintKind)

private val windowsPathSystem = System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)
private val commandPathLike = Regex("""(?:\..{1,12}$|[\\/])""")
private val commandToken = Regex(""""([^"]+)"|'([^']+)'|(\S+)""")
private val windowsAbsolutePath = Regex("""^[A-Za-z]:[\\/]""")

internal fun turnEvidencePathKey(path: String, caseInsensitive: Boolean = windowsPathSystem): String {
    val slashed = path.replace('\\', '/')
    val normalized = if (Regex("""^[A-Za-z]:/$""").matches(slashed)) slashed else slashed.trimEnd('/')
    return if (caseInsensitive) normalized.lowercase(Locale.ROOT) else normalized
}

/**
 * Paths explicitly carried by a file tool or visibly mentioned by a command.
 * These are hints for a bounded before/after probe and call correlation, never
 * proof by themselves that the path was written.
 */
internal fun toolPathHints(rawInput: Any?, basePath: String?): List<ToolPathHint> {
    val paths = LinkedHashMap<String, ToolPathHint>()
    val baseDirs = ArrayList<String>()
    val commands = ArrayList<String>()

    fun addPath(value: String?, kind: ToolPathHintKind, base: String?) {
        val raw = value?.trim()?.takeIf { it.length in 1..512 } ?: return
        val resolved = resolveHintPath(raw, base) ?: return
        val key = turnEvidencePathKey(resolved)
        paths.putIfAbsent(key, ToolPathHint(resolved, kind))
    }

    fun visit(element: JsonElement, inheritedBase: String?) {
        when (element) {
            is JsonObject -> {
                var localBase = inheritedBase
                element.forEach { (key, value) ->
                    if (key.lowercase(Locale.ROOT) in setOf("cwd", "workdir", "workingdirectory")) {
                        (value as? JsonPrimitive)?.contentOrNull?.let { candidate ->
                            resolveHintPath(candidate, inheritedBase ?: basePath)?.let(baseDirs::add)
                        }
                    }
                }
                localBase = baseDirs.lastOrNull() ?: inheritedBase
                element.forEach { (key, value) ->
                    val normalizedKey = key.lowercase(Locale.ROOT)
                    when {
                        normalizedKey in setOf("command", "cmd", "commandline", "script") ->
                            (value as? JsonPrimitive)?.contentOrNull?.let(commands::add)

                        normalizedKey in
                            setOf("filepath", "file_path", "file", "path", "target", "destination", "source") ->
                            (value as? JsonPrimitive)?.contentOrNull?.let {
                                addPath(it, ToolPathHintKind.DECLARED, localBase ?: basePath)
                            }
                    }
                    if (value !is JsonPrimitive) visit(value, localBase ?: basePath)
                }
            }

            is JsonArray -> element.forEach { visit(it, inheritedBase) }

            else -> Unit
        }
    }

    when (rawInput) {
        is JsonElement -> visit(rawInput, null)
        is String -> commands += rawInput
    }
    val commandBase = baseDirs.lastOrNull() ?: basePath
    commands.forEach { command ->
        commandToken.findAll(command).forEach { match ->
            val token = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            candidateTokens(token).forEach { candidate ->
                if (looksLikeCommandPath(candidate)) {
                    addPath(candidate, ToolPathHintKind.COMMAND, commandBase)
                }
            }
        }
    }
    return paths.values.take(32)
}

private fun candidateTokens(raw: String): List<String> {
    val token = raw.trim().trim(',', ';', ')', '(', '"', '\'')
    val withoutRedirect = token.trimStart('>', '<')
    val equals = withoutRedirect.indexOf('=')
    return listOfNotNull(
        withoutRedirect.takeIf { it.isNotBlank() },
        withoutRedirect.takeIf { equals in 1 until it.lastIndex }?.substring(equals + 1),
    )
}

private fun looksLikeCommandPath(token: String): Boolean {
    if (token.length !in 1..512) return false
    if (token.startsWith("-") || token.contains("://") ||
        token.any { it == '$' || it == '%' || it == '*' || it == '?' }
    ) {
        return false
    }
    if (token.equals("true", true) || token.equals("false", true)) return false
    return commandPathLike.containsMatchIn(token)
}

private fun resolveHintPath(raw: String, basePath: String?): String? {
    val unquoted = raw.trim().trim('"', '\'').removePrefix("file:///")
    if (unquoted.isBlank() || unquoted.contains('\u0000')) return null
    if (windowsAbsolutePath.containsMatchIn(unquoted)) return normalizeWindowsPath(unquoted)
    val windowsBase = basePath?.takeIf { windowsAbsolutePath.containsMatchIn(it) }
    if (windowsBase != null) return normalizeWindowsPath("$windowsBase/$unquoted")
    val parsed = runCatching { Path.of(unquoted) }.getOrNull() ?: return null
    val resolved = if (parsed.isAbsolute) {
        parsed
    } else {
        val base = basePath?.takeIf { it.isNotBlank() }?.let {
            runCatching { Path.of(it).toAbsolutePath() }.getOrNull()
        } ?: return null
        base.resolve(parsed)
    }
    return resolved.toAbsolutePath().normalize().toString().replace('\\', '/')
}

private fun normalizeWindowsPath(path: String): String {
    val slashed = path.replace('\\', '/')
    val segments = ArrayDeque<String>()
    for (part in slashed.substring(2).split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeLast()
            else -> segments.addLast(part)
        }
    }
    val prefix = slashed.substring(0, 2)
    return if (segments.isEmpty()) "$prefix/" else "$prefix/" + segments.joinToString("/")
}

internal data class ProbedPathChange(
    val path: String,
    val status: ChangeStatus,
    val before: ChangeFileSide,
    val evidence: ChangeEvidence,
)

/**
 * Bounded sampling for paths a tool explicitly names or a command visibly
 * mentions. It complements the VFS: VFS events may be absent for ignored,
 * external or not-yet-loaded files, while the probe can still compare the
 * exact candidate before and after the call.
 */
internal class ToolPathProbe(private val read: (Path) -> ChangeFileSide? = ::readTurnChangeFile) {
    private data class PathState(val side: ChangeFileSide, val size: Long, val modifiedAt: Long)

    private data class PendingCall(
        val turnId: String?,
        val hints: List<ToolPathHint>,
        val before: Map<String, PathState>,
    )

    private val pending = ConcurrentHashMap<String, PendingCall>()

    fun start(sessionId: String, callId: String, turnId: String?, rawInput: Any?, basePath: String?) {
        if (callId.isBlank()) return
        val hints = toolPathHints(rawInput, basePath)
        if (hints.isEmpty()) return
        val before = hints.associate { hint ->
            hint.path to snapshot(Path.of(hint.path))
        }.mapNotNull { (path, state) -> state?.let { path to it } }.toMap()
        pending.putIfAbsent(callKey(sessionId, callId), PendingCall(turnId, hints, before))
    }

    fun finish(sessionId: String, callId: String): List<ProbedPathChange> {
        val call = pending.remove(callKey(sessionId, callId)) ?: return emptyList()
        return call.hints.mapNotNull { hint ->
            val before = call.before[hint.path] ?: return@mapNotNull null
            val after = snapshot(Path.of(hint.path)) ?: return@mapNotNull null
            if (!changed(before, after)) return@mapNotNull null
            val status = when {
                !before.side.exists && after.side.exists -> ChangeStatus.ADDED
                before.side.exists && !after.side.exists -> ChangeStatus.DELETED
                before.side.exists && after.side.exists -> ChangeStatus.MODIFIED
                else -> return@mapNotNull null
            }
            val confidence = if (hint.kind == ToolPathHintKind.DECLARED) {
                ChangeEvidenceConfidence.CORRELATED
            } else {
                ChangeEvidenceConfidence.TURN_SCOPED
            }
            val basis = if (hint.kind == ToolPathHintKind.DECLARED) {
                ChangeEvidenceBasis.DECLARED_PATH
            } else {
                ChangeEvidenceBasis.COMMAND_PATH
            }
            ProbedPathChange(
                path = hint.path,
                status = status,
                before = before.side,
                evidence = ChangeEvidence(
                    source = ChangeEvidenceSource.PATH_PROBE,
                    confidence = confidence,
                    basis = basis,
                    callId = callId,
                    turnId = call.turnId,
                ),
            )
        }
    }

    private fun snapshot(path: Path): PathState? {
        if (!Files.exists(path)) return PathState(ChangeFileSide(false, null), 0, 0)
        if (!Files.isRegularFile(path)) return null
        val attributes =
            runCatching { Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java) }
                .getOrNull() ?: return null
        val side = runCatching { read(path) }.getOrNull() ?: ChangeFileSide(true, null)
        return PathState(side, attributes.size(), attributes.lastModifiedTime().toMillis())
    }

    private fun changed(before: PathState, after: PathState): Boolean {
        if (before.side.exists != after.side.exists) return true
        if (!before.side.exists) return false
        val beforeText = before.side.text
        val afterText = after.side.text
        if (beforeText != null && afterText != null) return beforeText != afterText
        return before.size != after.size || before.modifiedAt != after.modifiedAt
    }

    fun discardSession(sessionId: String) {
        pending.keys.removeIf { it.startsWith("$sessionId\u0000") }
    }

    private fun callKey(sessionId: String, callId: String): String = "$sessionId\u0000$callId"
}

internal data class WorkspaceAttribution(
    val sessionId: String,
    val turnId: String?,
    val callId: String?,
    val confidence: ChangeEvidenceConfidence,
    val basis: ChangeEvidenceBasis,
) {
    val evidence: ChangeEvidence
        get() = ChangeEvidence(
            source = ChangeEvidenceSource.WORKSPACE,
            confidence = confidence,
            basis = basis,
            callId = callId,
            turnId = turnId,
        )
}

/**
 * Project-level arbitration prevents the same VFS event from being assigned to
 * every open session. A unique path match wins; otherwise only an unambiguous
 * active call or cheap turn window is used. Ambiguity drops attribution rather
 * than guessing.
 */
internal class WorkspaceChangeAttributionHub(
    private val clock: () -> Long = System::currentTimeMillis,
    private val recentCallGraceMs: Long = 1_500L,
    private val caseInsensitivePaths: Boolean = windowsPathSystem,
) {
    private data class TurnWindow(val activityId: String)

    private data class CallWindow(
        val sessionId: String,
        val turnId: String?,
        val callId: String,
        val hints: Set<String>,
        var active: Boolean,
        var endedAt: Long? = null,
    )

    private val turns = HashMap<String, TurnWindow>()
    private val calls = LinkedHashMap<String, CallWindow>()

    @Synchronized
    fun setTurnActive(sessionId: String, activityId: String?) {
        if (activityId == null) turns.remove(sessionId) else turns[sessionId] = TurnWindow(activityId)
    }

    @Synchronized
    fun noteToolCall(
        sessionId: String,
        turnId: String?,
        callId: String,
        rawInput: Any?,
        terminal: Boolean,
        basePath: String?,
    ) {
        if (callId.isBlank()) return
        val key = "$sessionId\u0000$callId"
        val existing = calls[key]
        val hints = existing?.hints ?: toolPathHints(rawInput, basePath)
            .map { turnEvidencePathKey(it.path, caseInsensitivePaths) }
            .toSet()
        calls[key] = CallWindow(
            sessionId = sessionId,
            turnId = existing?.turnId ?: turnId,
            callId = callId,
            hints = hints,
            active = !terminal,
            endedAt = clock().takeIf { terminal },
        )
        prune(clock())
    }

    @Synchronized
    fun resolve(path: String): WorkspaceAttribution? {
        val now = clock()
        prune(now)
        val key = turnEvidencePathKey(path, caseInsensitivePaths)
        val matched = calls.values.filter { key in it.hints }
        if (matched.size == 1) return matched.single().toAttribution()
        if (matched.size > 1) return null

        val activeCalls = calls.values.filter { it.active }
        if (activeCalls.size == 1) {
            val call = activeCalls.single()
            return WorkspaceAttribution(
                sessionId = call.sessionId,
                turnId = call.turnId,
                callId = call.callId,
                confidence = ChangeEvidenceConfidence.TURN_SCOPED,
                basis = ChangeEvidenceBasis.SOLE_ACTIVE_CALL,
            )
        }
        if (activeCalls.isNotEmpty()) return null

        val recentCalls = calls.values.filter { !it.active }
        if (recentCalls.size == 1) return recentCalls.single().toAttribution()
        if (recentCalls.size > 1) return null

        // A turn with no active call is not enough to distinguish a model
        // command from a user save or an unrelated background writer.
        return null
    }

    @Synchronized
    fun releaseSession(sessionId: String) {
        turns.remove(sessionId)
        calls.entries.removeIf { it.value.sessionId == sessionId }
    }

    private fun CallWindow.toAttribution(): WorkspaceAttribution {
        val active = active
        return WorkspaceAttribution(
            sessionId = sessionId,
            turnId = turnId,
            callId = callId,
            confidence = if (active) ChangeEvidenceConfidence.CORRELATED else ChangeEvidenceConfidence.TURN_SCOPED,
            basis = if (active) ChangeEvidenceBasis.DECLARED_PATH else ChangeEvidenceBasis.RECENT_CALL,
        )
    }

    private fun prune(now: Long) {
        calls.entries.removeIf { (_, call) ->
            !call.active && call.endedAt?.let { now - it > recentCallGraceMs } != false
        }
    }
}

internal object WorkspaceChangeAttributionRegistry {
    private data class Entry(val hub: WorkspaceChangeAttributionHub, var references: Int)

    private val entries = HashMap<String, Entry>()

    @Synchronized
    fun acquire(projectPath: String?): WorkspaceChangeAttributionHub {
        val key = projectPath?.replace('\\', '/')?.trimEnd('/').orEmpty()
        val entry = entries[key]
        if (entry != null) {
            entry.references++
            return entry.hub
        }
        val hub = WorkspaceChangeAttributionHub()
        entries[key] = Entry(hub, 1)
        return hub
    }

    @Synchronized
    fun release(projectPath: String?, hub: WorkspaceChangeAttributionHub) {
        val key = projectPath?.replace('\\', '/')?.trimEnd('/').orEmpty()
        val entry = entries[key] ?: return
        if (entry.hub !== hub) return
        entry.references--
        if (entry.references <= 0) entries.remove(key)
    }
}
