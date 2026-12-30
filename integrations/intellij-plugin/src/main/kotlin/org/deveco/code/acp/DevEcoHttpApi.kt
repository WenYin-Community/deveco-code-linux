package org.deveco.code.acp

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.concurrency.AppExecutorUtil
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.deveco.code.MyMessageBundle
import org.deveco.code.search.GlobalSearchArtifactHit
import org.deveco.code.search.GlobalSearchGroupHit
import org.deveco.code.search.GlobalSearchResult
import org.deveco.code.search.GlobalSearchScope
import org.deveco.code.search.GlobalSearchSessionHit
import org.deveco.code.search.GlobalSearchTotals
import org.deveco.code.search.SearchArtifactKind
import org.deveco.code.session.model.configuration.ModelDetails
import org.deveco.code.session.ledger.ExternalFileCapture
import org.deveco.code.session.ledger.FileCaptureProtocol
import org.deveco.code.session.ledger.FileLedgerNotice
import org.deveco.code.session.ledger.FileLedgerNoticeReason
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.Comparator
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Structured form of the backend's `session.status` event payload.
 * `type` is "idle" | "retry" | "busy"; the remaining fields are present only on retry.
 */
internal data class SessionStatusInfo(
    val type: String,
    val attempt: Int? = null,
    val message: String? = null,
    val next: Long? = null,
)

internal data class ForkedSession(val id: String, val inheritedMessages: Int?)

/**
 * Minimal client for the DevEco Code HTTP endpoints that ACP does not expose:
 * session archive/diff, MCP server management, provider and model catalog, and
 * skill discovery with scope inference.
 *
 * Ported from DevEcoGenie's `DevEcoSessionHttpClient`. The ACP HTTP endpoint is
 * always loopback, so we never inherit the IDE's global HTTP proxy and force
 * HTTP/1.1 to work around DevEco Code 0.1.7's incomplete h2c Upgrade on PATCH.
 */
/** Structured HTTP 409 for preflight-refused file operations. */
internal class HttpConflictException(message: String) : IOException(message)
internal class HttpStatusException(val statusCode: Int, message: String) : IOException(message)

internal class DevEcoHttpApi(baseUrl: String, username: String?, password: String?) {
    private val baseUri: URI = URI.create(if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/")
    private val authorization: String? = password?.takeIf { it.isNotBlank() }?.let {
        "Basic " + Base64.getEncoder().encodeToString(
            ("${username?.takeIf { it.isNotBlank() } ?: "deveco"}:$it").toByteArray(StandardCharsets.UTF_8),
        )
    }

    private val client: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .proxy(NO_PROXY_SELECTOR)
        .build()

    enum class SkillScope { GLOBAL, PROJECT, BUILTIN }

    data class McpServerStatus(val name: String, val status: String, val error: String?)
    data class SkillEntry(
        val name: String,
        val description: String,
        val location: String,
        val scope: SkillScope,
        val enabled: Boolean,
        // Full SKILL.md body (frontmatter stripped) from /skill/status, which
        // spreads the skill Info schema. Empty for locally constructed entries
        // (disk scan, builtin placeholders). Used to reverse-match expanded
        // skill templates during replay (see session/model/SkillExpansion.kt).
        val content: String = "",
        val bundled: Boolean = false,
    )
    data class CodePaths(
        val home: String?,
        val config: String?,
        val projectConfig: String?,
        val worktree: String?,
        val directory: String,
    )
    data class ModelInfo(
        val providerId: String,
        val providerName: String,
        val modelId: String,
        val modelName: String,
        val source: String,
        val details: ModelDetails? = null,
    )
    data class ProviderInfo(
        val id: String,
        val name: String,
        val baseUrl: String?,
        val modelCount: Int,
        val hasAuth: Boolean = false,
    ) {
        // Displayed verbatim by the provider combo's default renderer. The
        // "connected" suffix lives here so the combo needs no custom renderer,
        // which would bypass the platform's New UI popup styling (rounded
        // inset selection, popup spacing).
        override fun toString(): String =
            if (hasAuth) "$name (${MyMessageBundle.message("settings.models.dialog.connected")})" else name
    }
    data class ProviderModelInfo(val id: String, val name: String)
    data class CustomModel(val id: String, val name: String)
    data class CustomProvider(
        val id: String,
        val name: String,
        val baseUrl: String,
        val apiKey: String?,
        val headers: Map<String, String>,
        val models: List<CustomModel>,
        val apiNpm: String = DEFAULT_API_NPM,
    ) {
        companion object {
            // Written into the provider definition's `npm` field; the backend
            // resolves it through its bundled SDK registry (BUNDLED_PROVIDERS
            // in provider.ts), so any of the supported ids works unchanged.
            const val DEFAULT_API_NPM = "@ai-sdk/openai-compatible"
        }
    }
    data class FileEditDiff(
        val path: String,
        val additions: Int,
        val deletions: Int,
        val beforeText: String?,
        val afterText: String?,
        val status: String? = null,
        val patch: String? = null,
        val fullContext: Boolean = false,
        /** The backend hit a size cap; [patch] is absent rather than a fake empty diff. */
        val truncated: Boolean = false,
        /** The file changed without a text hunk (empty file or mode-only change). */
        val noTextDiff: Boolean = false,
        /** No line counts are available for this file. */
        val binary: Boolean = false,
    )

    data class VcsBase(
        val state: String,
        val name: String?,
        val ref: String?,
        val mergeBase: String?,
    )

    /** Immutable commit/branch identity echoed by the backend for one read. */
    data class VcsResolution(
        val kind: String,
        val commitOid: String? = null,
        val parentOid: String? = null,
        val parentCount: Int = 0,
        val subject: String? = null,
        val sourceOid: String? = null,
        val targetOid: String? = null,
        val mergeBaseOid: String? = null,
    )

    data class VcsDiffSummary(
        val base: VcsBase?,
        val files: List<FileEditDiff>,
        /** Null for a complete response; set only by split summary reads. */
        val counts: String? = null,
        val resolution: VcsResolution? = null,
    )

    data class VcsSelection(
        val commitOid: String? = null,
        val sourceOid: String? = null,
        val targetOid: String? = null,
    )

    data class VcsCommitSummary(
        val oid: String,
        val shortOid: String,
        val subject: String,
        val author: String,
        val authoredAt: Long,
        val parentCount: Int,
        val isHead: Boolean,
    )

    data class VcsCommitPage(
        val headOid: String?,
        val commits: List<VcsCommitSummary>,
        val nextCursor: String?,
    )

    data class VcsBranchInfo(
        val name: String,
        val ref: String,
        val oid: String,
        val kind: String,
        val isCurrent: Boolean,
    )

    data class VcsBranchList(
        val currentRef: String?,
        val headOid: String?,
        val branches: List<VcsBranchInfo>,
        val truncated: Boolean,
    )

    data class VcsInfo(
        val isGit: Boolean,
        val branch: String?,
        val defaultBranch: String?,
        val detached: Boolean,
        val headOid: String? = null,
    )

    data class SessionMessageTime(
        val id: String,
        val role: String,
        val createdAt: Long,
        val completedAt: Long?,
        val errorName: String? = null,
        val errorMessage: String? = null,
        val errorType: String? = null,
        /** HTTP status the persisted error carries; null when it is absent or not a number. */
        val errorStatusCode: Int? = null,
        val parentID: String? = null,
        val partIds: Set<String> = emptySet(),
        val hasSubtaskPart: Boolean = false,
        val finish: String? = null,
        val providerId: String? = null,
        val modelId: String? = null,
        val contextTokens: Long = 0L,
        // The turn's user message carries only a compaction part: ACP replay emits
        // no chunk for it, so callers reconciling replayed USER rows must skip it.
        val hasCompactionPart: Boolean = false,
        // /debug status|clear persist a debug-state-part-only user message: replay
        // emits no user chunk for it (the marker travels as an agent chunk), so it
        // owns no local USER row and must be skipped like the compaction shape.
        // Sticky-enter turns carry a synthetic text part next to the marker and DO
        // replay into an internal-only USER row, hence the text-part companion flag.
        val hasDebugStatePart: Boolean = false,
        val hasTextPart: Boolean = false,
        val parts: List<SessionPart> = emptyList(),
    )

    data class RevertResult(
        /** True when the backend actually created the revert boundary. */
        val applied: Boolean,
        /** Non-null only when the backend actually captured a file snapshot. */
        val snapshot: String?,
        /** Patch files the backend reports for this revert, when available. */
        val files: List<String> = emptyList(),
        /**
         * False for a legacy backend that omitted `files`. In that case
         * `unrevert` may restore the whole tree, so the plugin must not use it
         * after compensating the target files itself.
         */
        val filesKnown: Boolean = false,
    )

    data class SessionPart(val id: String, val messageID: String, val type: String, val data: JsonObject)

    data class PendingQuestionOption(val label: String, val description: String?)
    data class PendingQuestionField(
        val header: String,
        val question: String,
        val options: List<PendingQuestionOption>,
        val multiple: Boolean,
        val custom: Boolean,
    )
    data class PendingQuestion(val id: String, val sessionId: String, val fields: List<PendingQuestionField>)

    fun renameSession(sessionId: String, directory: String, title: String) {
        val body = buildJsonObject { put("title", title) }
        sendJson(sessionPath(sessionId, directory), "PATCH", body, "session rename")
    }

    fun archiveSession(sessionId: String, directory: String, archivedAt: Long) {
        val body = buildJsonObject {
            put("time", buildJsonObject { put("archived", archivedAt) })
        }
        val path = "session/${encode(sessionId)}?directory=${encQuery(directory)}"
        sendJson(path, "PATCH", body, "session archive")
    }

    fun unarchiveSession(sessionId: String, directory: String) {
        val body = buildJsonObject {
            put("time", buildJsonObject { put("archived", JsonNull) })
        }
        val path = "session/${encode(sessionId)}?directory=${encQuery(directory)}"
        sendJson(path, "PATCH", body, "session unarchive")
    }

    /**
     * Copies the source session's history up to, but not including, [messageID].
     * A normal branch omits [sideChat]; side chats additionally persist their
     * inherited-message boundary.
     */
    fun forkSession(
        sessionId: String,
        directory: String,
        messageID: String? = null,
        sideChat: Boolean = true,
    ): ForkedSession {
        val path = "session/${encode(sessionId)}/fork?directory=${encQuery(directory)}"
        val body = buildJsonObject {
            if (messageID != null) put("messageID", messageID)
            if (sideChat) put("sideChat", true)
        }
        val parsed = Json.parseToJsonElement(sendJsonForResult(path, "POST", body, "session fork")) as? JsonObject
        val id = parsed?.str("id") ?: throw IOException("DevEco Code session fork returned no session id")
        val inheritedMessages = if (sideChat) {
            validSideChatBoundary(parsed)
                ?: throw IOException("DevEco Code session fork returned an invalid side-chat boundary")
        } else {
            null
        }
        return ForkedSession(id, inheritedMessages)
    }

    /**
     * Reverts the session to immediately before [messageId], restoring file snapshots.
     * The backend keeps the revert pending until the next prompt, which is the
     * "revert to this prompt" behavior.
     */
    fun revertMessage(
        sessionId: String,
        messageId: String,
        directory: String,
        partId: String? = null,
        skipFiles: Boolean = false,
        checkConflicts: Boolean = false,
    ): RevertResult {
        val body = buildJsonObject {
            put("messageID", messageId)
            if (partId != null) put("partID", partId)
            if (skipFiles) put("skipFiles", true)
            if (checkConflicts) put("checkConflicts", true)
        }
        val path = "session/${encode(sessionId)}/revert?directory=${encQuery(directory)}"
        val response = sendJsonForResult(path, "POST", body, "message revert")
        val parsed = runCatching { Json.parseToJsonElement(response) as? JsonObject }.getOrNull()
        val revert = parsed?.obj("revert")
        val snapshot = revert?.str("snapshot")
        val filesField = revert?.get("files") as? JsonArray
        val files = filesField
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
        return RevertResult(revert != null, snapshot, files, filesField != null)
    }

    fun fileCaptures(sessionId: String, directory: String): List<ExternalFileCapture> {
        val path = "session/${encode(sessionId)}/file-capture?directory=${encQuery(directory)}"
        val body = try {
            get(path)
        } catch (failure: HttpStatusException) {
            if (failure.statusCode == 404) return emptyList()
            throw failure
        }
        val items = Json.parseToJsonElement(body) as? JsonArray ?: return emptyList()
        return items.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val captureId = item.str("captureId") ?: return@mapNotNull null
            val files = (item["files"] as? JsonArray).orEmpty().mapNotNull { fileElement ->
                val file = fileElement as? JsonObject ?: return@mapNotNull null
                val pathRaw = file.str("pathRaw") ?: return@mapNotNull null
                org.deveco.code.session.ledger.CaptureFileRecord(
                    pathRaw = pathRaw,
                    resolvedPath = file.str("resolvedPath"),
                    previousPathRaw = file.str("previousPathRaw"),
                    resolvedPreviousPath = file.str("resolvedPreviousPath"),
                    beforeVersionId = file.str("beforeVersionId"),
                    previousBeforeVersionId = file.str("previousBeforeVersionId"),
                    intendedOperation = file.str("intendedOperation"),
                    operation = file.str("operation"),
                    afterVersionId = file.str("afterVersionId"),
                    targetBeforeVersionId = file.str("targetBeforeVersionId"),
                )
            }
            val notices = (item["notices"] as? JsonArray).orEmpty().mapNotNull { noticeElement ->
                val notice = noticeElement as? JsonObject ?: return@mapNotNull null
                val reason = when (notice.str("reason")) {
                    "FILE_TOO_LARGE" -> FileLedgerNoticeReason.FILE_TOO_LARGE
                    "SESSION_QUOTA" -> FileLedgerNoticeReason.SESSION_QUOTA
                    "UNSAFE_PATH" -> FileLedgerNoticeReason.UNSAFE_PATH
                    "IO_FAILURE" -> FileLedgerNoticeReason.IO_FAILURE
                    else -> return@mapNotNull null
                }
                FileLedgerNotice(notice.str("pathRaw").orEmpty(), reason)
            }
            ExternalFileCapture(
                captureId = captureId,
                messageId = item.str("messageId"),
                callId = item.str("callId"),
                adapter = item.str("adapter") ?: "unknown",
                files = files,
                notices = notices,
                committed = item["committed"]?.jsonPrimitive?.booleanOrNull == true,
                timestamp = item["timestamp"]?.jsonPrimitive?.longOrNull,
            )
        }
    }

    fun fileCaptureVersion(sessionId: String, versionId: String, directory: String): ByteArray? {
        val path = "session/${encode(sessionId)}/file-capture/version/${encode(versionId)}" +
            "?directory=${encQuery(directory)}"
        val response = try {
            get(path)
        } catch (failure: HttpStatusException) {
            if (failure.statusCode == 404) return null
            throw failure
        }
        val payload = Json.parseToJsonElement(response) as? JsonObject ?: return null
        val encoded = payload["data"]
            ?.takeIf { it is JsonPrimitive }?.jsonPrimitive?.contentOrNull
            ?: return null
        return runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
    }

    fun fileCaptureCapabilities(directory: String): FileCaptureProtocol {
        val path = "file-capture/capabilities?directory=${encQuery(directory)}"
        val response = try {
            get(path)
        } catch (failure: HttpStatusException) {
            if (failure.statusCode == 404) {
                return FileCaptureProtocol(known = false, reachable = true)
            }
            throw failure
        }
        val item = Json.parseToJsonElement(response) as? JsonObject ?: return FileCaptureProtocol()
        val version = item.str("version")?.toIntOrNull() ?: 0
        val enabled = item["enabled"]?.jsonPrimitive?.booleanOrNull == true
        return FileCaptureProtocol.fromCapabilities(version, enabled)
    }

    fun cleanupFileCaptureHistory(activeSessionIds: Set<String>, retentionMillis: Long, directory: String) {
        val body = buildJsonObject {
            put("activeSessionIDs", buildJsonArray { activeSessionIds.forEach { add(JsonPrimitive(it)) } })
            put("retentionMillis", retentionMillis)
        }
        try {
            sendJson(
                "file-capture/cleanup?directory=${encQuery(directory)}",
                "POST",
                body,
                "file capture cleanup",
            )
        } catch (failure: HttpStatusException) {
            if (failure.statusCode != 404) throw failure
        }
    }

    fun unrevertSession(sessionId: String, directory: String) {
        val path = "session/${encode(sessionId)}/unrevert?directory=${encQuery(directory)}"
        postEmpty(path, "message unrevert")
    }

    fun steerSession(
        sessionId: String,
        directory: String,
        messageId: String,
        parts: JsonArray,
        agent: String?,
        providerId: String?,
        modelId: String?,
        variant: String?,
    ) {
        val body = buildJsonObject {
            put("messageID", messageId)
            put("parts", parts)
            agent?.takeIf { it.isNotBlank() }?.let { put("agent", it) }
            variant?.takeIf { it.isNotBlank() }?.let { put("variant", it) }
            if (!providerId.isNullOrBlank() && !modelId.isNullOrBlank()) {
                putJsonObject("model") {
                    put("providerID", providerId)
                    put("modelID", modelId)
                }
            }
        }
        sendJson(
            "session/${encode(sessionId)}/steer?directory=${encQuery(directory)}",
            "POST",
            body,
            "session steer",
        )
    }

    /** True while the session has a revert pending cleanup by the next prompt. */
    fun sessionHasRevert(sessionId: String, directory: String): Boolean {
        val path = "session/${encode(sessionId)}?directory=${encQuery(directory)}"
        val parsed = Json.parseToJsonElement(get(path)) as? JsonObject ?: return false
        return parsed["revert"] != null && parsed["revert"] !is JsonNull
    }

    /** The persisted branch boundary is needed when a panel-side controller is recreated. */
    fun sideChatInheritedMessages(sessionId: String, directory: String): Int? {
        val path = "session/${encode(sessionId)}?directory=${encQuery(directory)}"
        val parsed = Json.parseToJsonElement(get(path)) as? JsonObject
        val sideChat = parsed?.obj("metadata")?.obj("sideChat") ?: return null
        val boundary = validSideChatBoundary(parsed)
        if (boundary == null) throw IOException("DevEco Code session $sessionId has an invalid side-chat boundary")
        return boundary
    }

    private fun validSideChatBoundary(session: JsonObject): Int? = session.obj("metadata")?.obj("sideChat")
        ?.get("inheritedMessages")?.jsonPrimitive?.intOrNull?.takeIf { it >= 0 }

    /** Deletes a session; true when the backend confirms the delete. */
    fun deleteSession(sessionId: String, directory: String): Boolean {
        val response = delete("session/${encode(sessionId)}?directory=${encQuery(directory)}")
        requireSuccess(response, "session deletion")
        return response.body()?.trim()?.toBooleanStrictOrNull() == true
    }

    /**
     * Deletes one message; its parts (including admitted image blobs) go with it
     * via the storage-level cascade. Throws on a busy session — the backend
     * refuses deletes while a turn is in flight.
     */
    fun deleteMessage(sessionId: String, messageId: String, directory: String): Boolean {
        val response =
            delete("session/${encode(sessionId)}/message/${encode(messageId)}?directory=${encQuery(directory)}")
        requireSuccess(response, "message deletion")
        return response.body()?.trim()?.toBooleanStrictOrNull() == true
    }

    /** Turn diff by default (no query beyond directory), or one explicit messageID. */
    fun sessionDiff(
        sessionId: String,
        directory: String,
        messageId: String? = null,
    ): List<FileEditDiff> {
        val messageQuery = messageId?.let { "&messageID=${encQuery(it)}" }.orEmpty()
        val path = "session/${encode(sessionId)}/diff?directory=${encQuery(directory)}$messageQuery"
        return parseFileDiffs(get(path)) ?: emptyList()
    }

    /**
     * File list and counts only: no patch, so opening a range never builds both
     * full sides of every file. The single-file detail call follows selection.
     */
    fun vcsDiffSummary(
        directory: String,
        mode: String,
        counts: String? = null,
        commitOid: String? = null,
        sourceOid: String? = null,
        targetOid: String? = null,
    ): VcsDiffSummary? {
        val path =
            "vcs/diff/summary?directory=${encQuery(directory)}&mode=${encQuery(mode)}" +
                selectionQuery(commitOid, sourceOid, targetOid) +
                counts?.let { "&counts=${encQuery(it)}" }.orEmpty()
        val response = runCatching { get(path, Duration.ofSeconds(30)) }
            .onFailure { log.debug("vcs diff summary read failed for mode $mode", it) }
            .getOrNull() ?: return null
        val parsed = runCatching { Json.parseToJsonElement(response) }.getOrNull() as? JsonObject ?: return null
        val files = parsed["files"] as? JsonArray ?: return null
        val base = parsed.obj("base")?.let { value ->
            val state = value.str("state") ?: return@let null
            VcsBase(state, value.str("name"), value.str("ref"), value.str("mergeBase"))
        }
        return VcsDiffSummary(
            base = base,
            files = parseFileDiffs(files.toString()) ?: return null,
            counts = parsed.str("counts"),
            resolution = parseVcsResolution(parsed.obj("resolution")),
        )
    }

    /** One file's full-context patch for the selected range. */
    fun vcsFileDiff(
        directory: String,
        mode: String,
        path: String,
        commitOid: String? = null,
        sourceOid: String? = null,
        targetOid: String? = null,
    ): List<FileEditDiff>? {
        val url =
            "vcs/diff?directory=${encQuery(directory)}&mode=${encQuery(mode)}&file=${encQuery(path)}" +
                selectionQuery(commitOid, sourceOid, targetOid)
        val response = runCatching { get(url) }
            .onFailure { log.debug("vcs file diff read failed for mode $mode", it) }
            .getOrNull() ?: return null
        return parseFileDiffs(response)
    }

    /**
     * Repository identity for the changes range menu. The backend reports an
     * explicit `isGit`, so a detached HEAD is still a git worktree.
     */
    fun vcsInfo(directory: String): VcsInfo? {
        val response = runCatching { get("vcs?directory=${encQuery(directory)}") }
            .onFailure { log.debug("vcs info read failed", it) }
            .getOrNull() ?: return null
        val parsed = runCatching { Json.parseToJsonElement(response) }.getOrNull() as? JsonObject ?: return null
        val branch = parsed.str("branch")
        val defaultBranch = parsed.str("default_branch")
        val isGit = parsed["isGit"]?.jsonPrimitive?.booleanOrNull ?: return null
        val detached = parsed["detached"]?.jsonPrimitive?.booleanOrNull ?: return null
        return VcsInfo(
            isGit,
            branch,
            defaultBranch,
            detached,
            parsed.str("headOid"),
        )
    }

    /** One page of commits reachable from HEAD; [cursor] keeps it anchored to one head. */
    fun vcsCommits(directory: String, limit: Int, cursor: String? = null): VcsCommitPage? {
        val url =
            "vcs/commits?directory=${encQuery(directory)}&limit=$limit" +
                cursor?.let { "&cursor=${encQuery(it)}" }.orEmpty()
        val response = runCatching { get(url) }
            .onFailure { log.debug("vcs commits read failed", it) }
            .getOrNull() ?: return null
        val parsed = runCatching { Json.parseToJsonElement(response) }.getOrNull() as? JsonObject ?: return null
        val items = parsed["commits"] as? JsonArray ?: return null
        val commits = items.mapNotNull { item ->
            val value = item as? JsonObject ?: return@mapNotNull null
            val oid = value.str("oid") ?: return@mapNotNull null
            VcsCommitSummary(
                oid = oid,
                shortOid = value.str("shortOid") ?: oid.take(7),
                subject = value.str("subject").orEmpty(),
                author = value.str("author").orEmpty(),
                authoredAt = value["authoredAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                parentCount = value["parentCount"]?.jsonPrimitive?.intOrNull ?: 0,
                isHead = value["isHead"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }
        return VcsCommitPage(parsed.str("headOid"), commits, parsed.str("nextCursor"))
    }

    fun vcsBranches(directory: String): VcsBranchList? {
        val response = runCatching { get("vcs/branches?directory=${encQuery(directory)}") }
            .onFailure { log.debug("vcs branches read failed", it) }
            .getOrNull() ?: return null
        val parsed = runCatching { Json.parseToJsonElement(response) }.getOrNull() as? JsonObject ?: return null
        val items = parsed["branches"] as? JsonArray ?: return null
        val branches = items.mapNotNull { item ->
            val value = item as? JsonObject ?: return@mapNotNull null
            VcsBranchInfo(
                name = value.str("name") ?: return@mapNotNull null,
                ref = value.str("ref") ?: return@mapNotNull null,
                oid = value.str("oid") ?: return@mapNotNull null,
                kind = value.str("kind") ?: return@mapNotNull null,
                isCurrent = value["isCurrent"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }
        return VcsBranchList(
            parsed.str("currentRef"),
            parsed.str("headOid"),
            branches,
            parsed["truncated"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    private fun selectionQuery(commitOid: String?, sourceOid: String?, targetOid: String?): String =
        buildString {
            commitOid?.let { append("&commitOid=").append(encQuery(it)) }
            sourceOid?.let { append("&sourceOid=").append(encQuery(it)) }
            targetOid?.let { append("&targetOid=").append(encQuery(it)) }
        }

    private fun parseVcsResolution(value: JsonObject?): VcsResolution? {
        if (value == null) return null
        val kind = value.str("kind") ?: return null
        return VcsResolution(
            kind = kind,
            commitOid = value.str("commitOid"),
            parentOid = value.str("parentOid"),
            parentCount = value["parentCount"]?.jsonPrimitive?.intOrNull ?: 0,
            subject = value.str("subject"),
            sourceOid = value.str("sourceOid"),
            targetOid = value.str("targetOid"),
            mergeBaseOid = value.str("mergeBaseOid"),
        )
    }

    private fun parseFileDiffs(response: String): List<FileEditDiff>? {
        val parsed = runCatching { Json.parseToJsonElement(response) }.getOrNull()
        if (parsed !is JsonArray) return null
        return parsed.mapNotNull { item ->
            val file = item as? JsonObject ?: return@mapNotNull null
            val pathValue = file.str("file") ?: return@mapNotNull null
            val additions = file["additions"]?.jsonPrimitive?.intOrNull ?: -1
            val deletions = file["deletions"]?.jsonPrimitive?.intOrNull ?: -1
            val patch = file.str("patch")
            val texts = patchTexts(patch)
            FileEditDiff(
                pathValue,
                additions,
                deletions,
                texts.first,
                texts.second,
                file.str("status"),
                patch,
                file["fullContext"]?.jsonPrimitive?.booleanOrNull == true,
                file["truncated"]?.jsonPrimitive?.booleanOrNull == true,
                file["noTextDiff"]?.jsonPrimitive?.booleanOrNull == true,
                file["binary"]?.jsonPrimitive?.booleanOrNull == true,
            )
        }
    }

    fun sessionMessages(
        sessionId: String,
        directory: String,
        limit: Int = 0,
        timeout: Duration = Duration.ofSeconds(10),
    ): List<SessionMessageTime> {
        val path = "session/${encode(sessionId)}/message?directory=${encQuery(directory)}&limit=$limit"
        val response = get(path, timeout)
        val parsed = Json.parseToJsonElement(response)
        if (parsed !is JsonArray) return emptyList()
        return parsed.mapNotNull { item ->
            val message = item as? JsonObject ?: return@mapNotNull null
            val info = message.obj("info") ?: return@mapNotNull null
            val id = info.str("id") ?: return@mapNotNull null
            val role = info.str("role") ?: return@mapNotNull null
            val time = info.obj("time") ?: return@mapNotNull null
            val created = time["created"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val completed = time["completed"]?.jsonPrimitive?.longOrNull
            val error = info.obj("error")
            val errorName = error?.str("name")
            val errorMessage = error?.obj("data")?.str("message")
            val errorType = error?.obj("data")?.str("responseBody")?.let(::gatewayErrorType)
            // Only a JSON number is a status code; a quoted value stays unknown.
            val errorStatusCode = (error?.obj("data")?.get("statusCode") as? JsonPrimitive)
                ?.takeUnless { it.isString }
                ?.intOrNull
            val parentID = info.str("parentID")
            val providerId = info.str("providerID")
            val modelId = info.str("modelID")
            val tokens = info.obj("tokens")
            val inputTokens = tokens?.get("input")?.jsonPrimitive?.longOrNull ?: 0L
            val cachedReadTokens = tokens?.obj("cache")?.get("read")?.jsonPrimitive?.longOrNull ?: 0L
            val parts = message["parts"]?.jsonArray.orEmpty()
            val partIds = parts.flatMap { part ->
                val value = part as? JsonObject ?: return@flatMap emptyList()
                listOfNotNull(value.str("id"), value.str("callID"))
            }.toSet()
            val hasSubtaskPart = parts.any { part -> (part as? JsonObject)?.str("type") == "subtask" }
            val hasCompactionPart = parts.any { part -> (part as? JsonObject)?.str("type") == "compaction" }
            val hasDebugStatePart = parts.any { part -> (part as? JsonObject)?.str("type") == "debug-state" }
            val hasTextPart = parts.any { part -> (part as? JsonObject)?.str("type") == "text" }
            SessionMessageTime(
                id = id,
                role = role,
                createdAt = created,
                completedAt = completed,
                errorName = errorName,
                errorMessage = errorMessage,
                errorType = errorType,
                errorStatusCode = errorStatusCode,
                parentID = parentID,
                partIds = partIds,
                hasSubtaskPart = hasSubtaskPart,
                providerId = providerId,
                modelId = modelId,
                contextTokens = inputTokens + cachedReadTokens,
                hasCompactionPart = hasCompactionPart,
                hasDebugStatePart = hasDebugStatePart,
                hasTextPart = hasTextPart,
                parts = parts.mapNotNull { element ->
                    val part = element as? JsonObject ?: return@mapNotNull null
                    val type = part.str("type") ?: return@mapNotNull null
                    SessionPart(
                        id = part.str("id") ?: return@mapNotNull null,
                        messageID = part.str("messageID") ?: id,
                        type = type,
                        // Image file parts persist their payload as an inline data:
                        // URI. Rendering reads attachments from the local caches, so
                        // dropping the body here keeps snapshot parsing/retention from
                        // growing with every image the session ever carried.
                        data = if (type == "file") part.withoutInlineDataUri() else part,
                    )
                },
            )
        }
    }

    fun globalSearch(
        query: String,
        kind: String,
        workspaceId: String?,
        limit: Int,
        offset: Int,
        directory: String,
    ): GlobalSearchResult {
        val path = buildString {
            append("search?q=")
            append(encQuery(query))
            append("&kind=")
            append(encQuery(kind))
            append("&limit=")
            append(limit)
            append("&offset=")
            append(offset)
            append("&directory=")
            append(encQuery(directory))
            if (!workspaceId.isNullOrBlank()) {
                append("&workspaceID=")
                append(encQuery(workspaceId))
            }
        }
        return parseGlobalSearch(get(path))
    }

    internal fun parseGlobalSearch(response: String): GlobalSearchResult {
        val root = runCatching { Json.parseToJsonElement(response) }.getOrNull() as? JsonObject
            ?: return GlobalSearchResult()
        val sessions = (root["sessions"] as? JsonArray).orEmpty().mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            GlobalSearchSessionHit(
                sessionID = obj.str("sessionID") ?: return@mapNotNull null,
                title = obj.str("title").orEmpty(),
                scope = parseSearchScope(obj.obj("scope")) ?: return@mapNotNull null,
                snippet = obj.str("snippet").orEmpty(),
                updatedAt = obj["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                archived = obj["archived"]?.jsonPrimitive?.booleanOrNull ?: false,
                matchCount = obj["matchCount"]?.jsonPrimitive?.intOrNull ?: 0,
            )
        }
        val groups = (root["groups"] as? JsonArray).orEmpty().mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            GlobalSearchGroupHit(
                scope = parseSearchScope(obj.obj("scope")) ?: return@mapNotNull null,
                name = obj.str("name").orEmpty(),
                sessionCount = obj["sessionCount"]?.jsonPrimitive?.intOrNull ?: 0,
                updatedAt = obj["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }
        val artifacts = (root["artifacts"] as? JsonArray).orEmpty().mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val kind = SearchArtifactKind.entries.firstOrNull { it.wire == obj.str("kind") }
                ?: SearchArtifactKind.OTHER
            GlobalSearchArtifactHit(
                scope = parseSearchScope(obj.obj("scope")) ?: return@mapNotNull null,
                sessionID = obj.str("sessionID").orEmpty(),
                path = obj.str("path") ?: return@mapNotNull null,
                relativePath = obj.str("relativePath").orEmpty(),
                name = obj.str("name").orEmpty(),
                kind = kind,
                sizeBytes = obj["sizeBytes"]?.jsonPrimitive?.longOrNull,
                updatedAt = obj["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }
        val totals = root.obj("totals")
        return GlobalSearchResult(
            sessions = sessions,
            groups = groups,
            artifacts = artifacts,
            totals = GlobalSearchTotals(
                all = totals?.get("all")?.jsonPrimitive?.intOrNull ?: 0,
                sessions = totals?.get("sessions")?.jsonPrimitive?.intOrNull ?: 0,
                groups = totals?.get("groups")?.jsonPrimitive?.intOrNull ?: 0,
                artifacts = totals?.get("artifacts")?.jsonPrimitive?.intOrNull ?: 0,
            ),
        )
    }

    private fun parseSearchScope(value: JsonObject?): GlobalSearchScope? {
        val projectID = value?.str("projectID") ?: return null
        return GlobalSearchScope(
            projectID = projectID,
            workspaceID = value.str("workspaceID"),
            directory = value.str("directory").orEmpty(),
            displayName = value.str("displayName").orEmpty(),
        )
    }

    /**
     * Gateway error type and message of a session's newest assistant message,
     * or null when the newest message is not an assistant message carrying an
     * error. The paged message endpoint returns newest-first, so limit=1 reads
     * the last word of the conversation. ACP does not carry backend errors
     * (e.g. credit exhaustion), so the plugin reads them back over HTTP after
     * a turn.
     */
    fun lastAssistantCreditError(
        sessionId: String,
        directory: String,
        expectedParentId: String? = null,
    ): Pair<String, String>? {
        val path = "session/${encode(sessionId)}/message?directory=${encQuery(directory)}&limit=1"
        val body = runCatching { get(path, Duration.ofSeconds(2)) }.getOrNull() ?: return null
        val error = parseLastAssistantError(body) ?: return null
        if (expectedParentId != null && error.parentID != null && error.parentID != expectedParentId) return null
        val type = error.responseBody?.let(::gatewayErrorType).orEmpty()
        return type to error.message
    }

    /** Busy session ids plus the roots that own them (a busy descendant each). */
    data class SubagentProbe(
        val roots: Set<String>,
        val busy: Set<String>,
        val parents: Map<String, String>,
        /** True when the session list hit the page cap, so [parents] is partial. */
        val truncated: Boolean,
    )

    /**
     * Roots that are idle themselves but still have a busy descendant — a
     * background subagent outliving the turn that spawned it. The backend drops
     * the parent/child ACP link as soon as the task tool part completes, so this
     * cross-reference is the only remaining signal.
     */
    fun sessionSuggestions(
        sessionId: String,
        directory: String,
        model: String?,
        userMessageId: String,
        assistantMessageIds: List<String>,
    ): List<String> {
        val body = buildJsonObject {
            model?.takeIf { it.isNotBlank() }?.let { put("model", it) }
            put("userMessageID", userMessageId)
            put("assistantMessageIDs", JsonArray(assistantMessageIds.map { JsonPrimitive(it) }))
        }
        val path = "session/${encode(sessionId)}/suggestions?directory=${encQuery(directory)}"
        val response = sendJsonForResult(path, "POST", body, "session suggestions", timeoutSeconds = 60)
        val parsed = Json.parseToJsonElement(response) as? JsonObject ?: return emptyList()
        return (parsed["suggestions"] as? JsonArray)
            .orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .take(3)
    }

    fun sessionsWithBusySubagents(directory: String): SubagentProbe {
        val query = encQuery(directory)
        val status = Json.parseToJsonElement(get("session/status?directory=$query"))
        if (status !is JsonObject) return SubagentProbe(emptySet(), emptySet(), emptyMap(), false)
        val busy = status.entries.mapNotNull { (id, value) ->
            if ((value as? JsonObject)?.str("type") == "idle") null else id
        }.toSet()
        if (busy.isEmpty()) return SubagentProbe(emptySet(), emptySet(), emptyMap(), false)

        val parents = HashMap<String, String>()
        var rows = 0
        when (val sessions = Json.parseToJsonElement(get("session?directory=$query&limit=$SESSION_PAGE_LIMIT"))) {
            is JsonArray -> {
                rows = sessions.size
                for (item in sessions) {
                    val session = item as? JsonObject ?: continue
                    val id = session.str("id") ?: continue
                    session.str("parentID")?.let { parents[id] = it }
                }
            }

            else -> return SubagentProbe(emptySet(), emptySet(), emptyMap(), false)
        }

        val roots = LinkedHashSet<String>()
        for (id in busy) {
            var current = id
            var hop = 0
            while (parents.containsKey(current) && hop++ < 10) {
                current = parents[current]!!
            }
            if (current != id) roots.add(current)
        }
        return SubagentProbe(roots, busy, parents, rows >= SESSION_PAGE_LIMIT)
    }

    /**
     * Terminal-state probe of a finished subagent, read from its own session
     * (newest assistant message, picked by created-time because the paged
     * message endpoint returns newest-first; the backend has no failed session
     * status, so a finalized message's error is the only terminal kind). A
     * transport failure or malformed response is [ProbeFailed], and an
     * unfinalized message is [NotFinalized] — neither may settle a card: both
     * also occur transiently while the child is alive (finalization lag, one
     * flaky request), and the settle fold locks the card against later
     * corrections.
     */
    sealed interface SubagentProbeOutcome {
        data class Finalized(val state: String, val body: String?) : SubagentProbeOutcome
        data object NotFinalized : SubagentProbeOutcome
        data object ProbeFailed : SubagentProbeOutcome
    }

    fun sessionFinalAssistant(sessionId: String, directory: String): SubagentProbeOutcome {
        val path = "session/${encode(sessionId)}/message?directory=${encQuery(directory)}&limit=50"
        val parsed = runCatching { Json.parseToJsonElement(get(path)) as? JsonArray }
            .onFailure { log.debug("Failed to read finished subagent output", it) }
            .getOrNull() ?: return SubagentProbeOutcome.ProbeFailed
        var bestCreated = -1L
        var best: JsonObject? = null
        for (item in parsed) {
            val message = item as? JsonObject ?: continue
            val info = message.obj("info") ?: continue
            if (info.str("role") != "assistant") continue
            val created = info.obj("time")?.get("created")?.jsonPrimitive?.longOrNull ?: continue
            if (created > bestCreated) {
                bestCreated = created
                best = message
            }
        }
        // No assistant message at all: nothing terminal has happened yet.
        val message = best ?: return SubagentProbeOutcome.NotFinalized
        val info = message.obj("info") ?: return SubagentProbeOutcome.ProbeFailed
        // Unfinalized: either finalization lag on a live child or a turn frozen
        // by a lost backend — a later trigger re-probes instead of folding.
        if (info.obj("time")?.get("completed")?.jsonPrimitive?.longOrNull == null) {
            return SubagentProbeOutcome.NotFinalized
        }
        val text = message.array("parts")?.mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull null
            if (obj.str("type") != "text") null else obj.str("text")
        }?.joinToString("\n")?.takeIf { it.isNotBlank() }
        val error = info.obj("error") ?: return SubagentProbeOutcome.Finalized("completed", text)
        val reason = error.obj("data")?.str("message")
        val state = if (error.str("name") == "MessageAbortedError") "cancelled" else "error"
        return SubagentProbeOutcome.Finalized(state, text ?: reason)
    }

    // ── Subagent transcript (details view) ─────────────────────────────────

    enum class TranscriptKind { TEXT, REASONING, TOOL, ERROR }

    data class TranscriptToolCall(
        val name: String,
        val status: String,
        val title: String?,
        val input: String?,
        val output: String?,
        val exitCode: Int? = null,
    )

    /** One renderable row of a session transcript. */
    data class TranscriptEntry(
        val id: String,
        val role: String,
        val kind: TranscriptKind,
        val text: String,
        val tool: TranscriptToolCall? = null,
        // Message-level stamps: the footer's end time must survive replayed
        // cancelled cards whose tool part lost its metadata, so the transcript
        // itself is the authoritative end-time source.
        val createdAt: Long = 0,
        val completedAt: Long = 0,
    )

    data class TranscriptResult(
        val entries: List<TranscriptEntry>,
        val messageCount: Int,
        /** True when the endpoint hit the page cap, so older messages are dropped. */
        val truncated: Boolean,
    )

    /**
     * Full transcript of a (sub)session for the subagent details view. The paged
     * endpoint returns newest-first, so messages are reversed into chronological
     * order. Tool inputs/outputs are pretty-printed and capped per field so a
     * giant read cannot blow up the renderer.
     */
    fun sessionTranscript(sessionId: String, directory: String): TranscriptResult {
        val path = "session/${encode(
            sessionId,
        )}/message?directory=${encQuery(directory)}&limit=$TRANSCRIPT_MESSAGE_LIMIT"
        return parseTranscript(get(path))
    }

    /** Response-body parser split out from [sessionTranscript] so tests need no HTTP. */
    internal fun parseTranscript(response: String): TranscriptResult {
        val parsed = runCatching { Json.parseToJsonElement(response) }.getOrNull() as? JsonArray
            ?: return TranscriptResult(emptyList(), 0, false)
        // Order by creation time, not response order: the paged endpoint's
        // direction is not dependable across backends, while info.time.created
        // is always stamped. Ties (or missing stamps) keep the response order.
        val chronological = parsed.withIndex()
            .sortedWith(compareBy({ it.value.messageCreated() }, { it.index }))
            .map { it.value }
        val entries = chronological.flatMap { item ->
            transcriptEntries(item as? JsonObject ?: return@flatMap emptyList())
        }
        return TranscriptResult(entries, parsed.size, parsed.size >= TRANSCRIPT_MESSAGE_LIMIT)
    }

    private fun JsonElement.messageCreated(): Long =
        (this as? JsonObject)?.obj("info")?.obj("time")?.get("created")?.jsonPrimitive?.longOrNull ?: 0L

    private fun transcriptEntries(message: JsonObject): List<TranscriptEntry> {
        val info = message.obj("info") ?: return emptyList()
        val messageId = info.str("id") ?: return emptyList()
        val role = info.str("role") ?: return emptyList()
        if (role != "user" && role != "assistant") return emptyList()
        // Message stamps ride along on every part so the details footer can end
        // on the transcript's own time even when the tool part lost its metadata.
        val time = info.obj("time")
        val created = time?.get("created")?.jsonPrimitive?.longOrNull ?: 0L
        val completed = time?.get("completed")?.jsonPrimitive?.longOrNull ?: 0L
        val entries = message.array("parts").orEmpty()
            .mapNotNull { transcriptEntry(messageId, role, it as? JsonObject, created, completed) }
        // A failed turn is durable on the message; surface it as its own row so
        // the details view explains why the transcript stops.
        val error = info.obj("error")
        val errorText = error?.let { it.obj("data")?.str("message") ?: it.str("name") }
        return if (errorText.isNullOrBlank()) {
            entries
        } else {
            entries +
                TranscriptEntry(
                    "$messageId-error",
                    role,
                    TranscriptKind.ERROR,
                    errorText,
                    createdAt = created,
                    completedAt = completed,
                )
        }
    }

    private fun transcriptEntry(
        messageId: String,
        role: String,
        part: JsonObject?,
        createdAt: Long,
        completedAt: Long,
    ): TranscriptEntry? {
        if (part == null) return null
        val partId = part.str("id") ?: messageId
        return when (part.str("type")) {
            // Server-ignored text parts are model-facing injections, not transcript.
            "text" -> if (part["ignored"]?.jsonPrimitive?.booleanOrNull == true) {
                null
            } else {
                part.str("text")?.let {
                    TranscriptEntry(
                        partId,
                        role,
                        TranscriptKind.TEXT,
                        it,
                        createdAt = createdAt,
                        completedAt = completedAt,
                    )
                }
            }

            "reasoning" -> part.str("text")
                ?.let {
                    TranscriptEntry(
                        partId,
                        role,
                        TranscriptKind.REASONING,
                        it,
                        createdAt = createdAt,
                        completedAt = completedAt,
                    )
                }

            "tool" -> transcriptToolEntry(partId, role, part, createdAt, completedAt)

            else -> null
        }
    }

    private fun transcriptToolEntry(
        partId: String,
        role: String,
        part: JsonObject,
        createdAt: Long,
        completedAt: Long,
    ): TranscriptEntry? {
        val state = part.obj("state") ?: return null
        val status = state.str("status") ?: "pending"
        val output = when (status) {
            "completed" -> state.str("output")
            "error" -> state.str("error")
            else -> null
        }
        val tool = TranscriptToolCall(
            name = part.str("tool") ?: "tool",
            status = status,
            title = state.str("title"),
            input = state.obj("input")?.let { capTranscriptField(prettyJson(it)) },
            output = output?.let { capTranscriptField(it) },
            exitCode = AcpToolInputParser.shellExitCode(state.obj("metadata")),
        )
        return TranscriptEntry(
            partId,
            role,
            TranscriptKind.TOOL,
            tool.title.orEmpty(),
            tool,
            createdAt = createdAt,
            completedAt = completedAt,
        )
    }

    private fun prettyJson(value: JsonElement): String =
        runCatching { TRANSCRIPT_JSON.encodeToString(JsonElement.serializer(), value) }
            .getOrDefault(value.toString())

    private fun capTranscriptField(text: String): String =
        if (text.length <= TRANSCRIPT_FIELD_LIMIT) text else text.take(TRANSCRIPT_FIELD_LIMIT) + "…"

    /**
     * Aborts a (sub)session's running execution. The HTTP abort is session-id
     * based, unlike ACP cancel which only resolves ACP-registered sessions and
     * therefore never reaches task subagent children.
     */
    fun abortSession(sessionId: String, directory: String) {
        postEmpty("session/${encode(sessionId)}/abort?directory=${encQuery(directory)}", "abortSession")
    }

    /** A child (subagent) session row, for relinking replayed cards. */
    data class ChildSessionInfo(
        val id: String,
        val title: String,
        val created: Long,
        val modelId: String?,
        val providerId: String?,
    )

    /**
     * Direct children of a session, oldest-first. Error/abort part states drop
     * their metadata, so replayed cancelled THINK cards lose the child link;
     * the child rows survive server-side and are matched back by title/order.
     */
    fun sessionChildren(parentId: String, directory: String): List<ChildSessionInfo> =
        parseChildren(get("session/${encode(parentId)}/children?directory=${encQuery(directory)}"))

    /** Response-body parser split out from [sessionChildren] so tests need no HTTP. */
    internal fun parseChildren(response: String): List<ChildSessionInfo> {
        val parsed = runCatching { Json.parseToJsonElement(response) }.getOrNull() as? JsonArray
            ?: return emptyList()
        return parsed.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            val model = obj.obj("model")
            ChildSessionInfo(
                id = id,
                title = obj.str("title").orEmpty(),
                created = obj.obj("time")?.get("created")?.jsonPrimitive?.longOrNull ?: 0L,
                modelId = model?.str("modelID") ?: model?.str("id"),
                providerId = model?.str("providerID"),
            )
        }.sortedBy { it.created }
    }

    /** Server-authoritative non-archived root session ids for a workspace. */
    fun activeSessionIds(directory: String): Set<String> {
        val path = "session?directory=${encQuery(directory)}&roots=true&limit=1000"
        val response = get(path)
        val parsed = Json.parseToJsonElement(response)
        if (parsed !is JsonArray) return emptySet()
        val result = LinkedHashSet<String>()
        for (item in parsed) {
            val session = item as? JsonObject ?: continue
            val id = session.str("id") ?: continue
            val time = session.obj("time")
            if (time?.get("archived")?.jsonPrimitive?.contentOrNull != null) continue
            result.add(id)
        }
        return result
    }

    /** Pending question requests the backend is blocked on; used to re-render a card the ACP push missed. */
    fun pendingQuestions(directory: String): List<PendingQuestion> {
        val parsed = Json.parseToJsonElement(get("question?directory=${encQuery(directory)}"))
        if (parsed !is JsonArray) return emptyList()
        return parsed.mapNotNull { item ->
            val request = item as? JsonObject ?: return@mapNotNull null
            val id = request.str("id") ?: return@mapNotNull null
            val sessionId = request.str("sessionID") ?: return@mapNotNull null
            val questions = request.get("questions")?.jsonArray ?: return@mapNotNull null
            val fields = questions.mapNotNull { question ->
                val obj = question as? JsonObject ?: return@mapNotNull null
                PendingQuestionField(
                    header = obj.str("header").orEmpty(),
                    question = obj.str("question").orEmpty(),
                    options = obj.get("options")?.jsonArray?.mapNotNull { option ->
                        val optionObj = option as? JsonObject ?: return@mapNotNull null
                        PendingQuestionOption(
                            optionObj.str("label") ?: return@mapNotNull null,
                            optionObj.str("description"),
                        )
                    }.orEmpty(),
                    multiple = obj.get("multiple")?.jsonPrimitive?.booleanOrNull ?: false,
                    custom = obj.get("custom")?.jsonPrimitive?.booleanOrNull ?: true,
                )
            }
            PendingQuestion(id, sessionId, fields)
        }
    }

    fun replyQuestion(requestID: String, answers: List<List<String>>, directory: String) {
        val body = buildJsonObject {
            put("answers", JsonArray(answers.map { answer -> JsonArray(answer.map(::JsonPrimitive)) }))
        }
        sendJson("question/${encode(requestID)}/reply?directory=${encQuery(directory)}", "POST", body, "question reply")
    }

    fun rejectQuestion(requestID: String, directory: String) {
        postEmpty("question/${encode(requestID)}/reject?directory=${encQuery(directory)}", "question reject")
    }

    fun mcpServers(directory: String): List<McpServerStatus> {
        val path = "mcp?directory=${encQuery(directory)}"
        val response = get(path)
        val parsed = Json.parseToJsonElement(response)
        if (parsed !is JsonObject) return emptyList()
        return parsed.entries.mapNotNull { (name, value) ->
            val obj = value as? JsonObject ?: return@mapNotNull null
            McpServerStatus(name, obj.str("status") ?: "unknown", obj.str("error"))
        }
    }

    fun setMcpServerEnabled(name: String, directory: String, enabled: Boolean) {
        val action = if (enabled) "connect" else "disconnect"
        val path = "mcp/${encode(name)}/$action?directory=${encQuery(directory)}"
        postEmpty(path, "MCP $action")
    }

    fun addMcpServer(name: String, config: JsonObject, directory: String) {
        require(name.isNotBlank()) { "MCP server name is required" }
        val body = buildJsonObject {
            put("name", name)
            put("config", config)
        }
        val query = encQuery(directory)
        sendJson("mcp?directory=$query", "POST", body, "MCP server add")
        val persist = buildJsonObject {
            put("mcp", buildJsonObject { put(name, config) })
        }
        sendJson("config?directory=$query", "PATCH", persist, "MCP server configuration")
    }

    /**
     * Migration-only variant: persists an mcp section patch WITHOUT the runtime
     * registration POST — migrated servers must not be spawned, only restored.
     */
    fun addMcpConfigPatch(config: JsonObject, directory: String) {
        sendJson("config?directory=${encQuery(directory)}", "PATCH", config, "MCP server configuration")
    }

    /**
     * Persists config into the GLOBAL config file (`<config>/deveco.json(c)`)
     * via PATCH /global/config. Studio mode's PATCH /config always writes the
     * per-project deveco.json, so global-scope writes must use this endpoint.
     */
    fun updateGlobalConfig(config: JsonObject) {
        sendJson("global/config", "PATCH", config, "global config update")
    }

    data class CommandEntry(
        val name: String,
        val description: String?,
        val source: String?,
        // True when the command is explicitly configured as an isolated subtask
        // (/analyze, /review). The server replaces the typed text with a subtask
        // part, so echoing it as a user bubble would diverge from the transcript.
        // Replay emits no chunk for such a turn either, so callers keying
        // per-user-message decorations (original texts) need this flag.
        val subtask: Boolean = false,
        // The command template as the registry serves it (builtins arrive with
        // ${path} already resolved). Null when the value is not a plain string —
        // MCP prompt templates resolve lazily and never serialize to one. Lets
        // the send path echo the same expanded text the server persists.
        val template: String? = null,
    )

    // Full command registry (builtins + spec templates + skills + config commands),
    // the same source the ACP available_commands_update broadcast carries. Unlike that
    // one-shot notification this request/response path cannot be lost to a race.
    fun commands(directory: String): List<CommandEntry> {
        val path = "command?directory=${encQuery(directory)}"
        val parsed = Json.parseToJsonElement(get(path))
        if (parsed !is JsonArray) return emptyList()
        return parsed.mapNotNull { item ->
            val value = item as? JsonObject ?: return@mapNotNull null
            val name = value.str("name") ?: return@mapNotNull null
            CommandEntry(
                name = name,
                description = value.str("description"),
                source = value.str("source"),
                subtask = value["subtask"]?.jsonPrimitive?.booleanOrNull ?: false,
                template = value.str("template"),
            )
        }
    }

    // ---- MCP settings management (dedicated endpoints; never instance/dispose) ----

    /** Runtime status of one MCP server, as returned by PUT/enabled/connect responses. */
    data class McpStatusInfo(val status: String, val error: String?)

    /** Manual OAuth flow step 1 result (POST /mcp/:name/auth): the URL to
     *  open in the browser, or null when the server connected directly with
     *  existing credentials (they are shared per server name, so another
     *  project's auth or a just-finished auto flow can satisfy this start)
     *  — no new authorization is needed and the caller reruns the auto flow,
     *  whose startAuth direct-connect branch stores the connection. The
     *  response's oauthState is backend-internal (the callback validates it
     *  against the stored flow); the plugin never needs it. */
    data class McpAuthStartInfo(val authorizationUrl: String?)

    /** One row of GET /mcp/detail: global-side config + runtime status. */
    data class McpServerDetail(
        val name: String,
        val config: JsonObject,
        val scope: String,
        val overridden: Boolean,
        val status: String?,
        val statusError: String?,
    )

    data class McpToolParameter(val name: String, val description: String, val required: Boolean)

    /** Tool entry of GET /mcp/:name/tools. No per-tool enablement: FR-9 was
     *  removed from the backend contract, tools list only what the server
     *  exposes. */
    data class McpToolInfo(
        val id: String,
        val name: String,
        val description: String,
        val parameters: List<McpToolParameter>,
    )

    data class McpToolsResponse(
        val name: String,
        val status: String?,
        val statusError: String?,
        val tools: List<McpToolInfo>,
    )

    /**
     * Live view of configured MCP servers (GET /mcp/detail): configs merged
     * from the files in loader priority, runtime status, per-entry scope and
     * the project-override flag. Values are masked unless [reveal] is set
     * (edit-dialog prefill only).
     */
    fun mcpDetail(directory: String, reveal: Boolean = false): List<McpServerDetail> {
        val path = "mcp/detail?directory=${encQuery(directory)}" + if (reveal) "&reveal=true" else ""
        // First call after a backend restart pays the instance bootstrap, which
        // connects enabled remote MCP servers (~30s worst case) — see
        // McpSettingsConfigurable.reload for the matching poll guard.
        val parsed = Json.parseToJsonElement(get(path, Duration.ofSeconds(35)))
        if (parsed !is JsonObject) return emptyList()
        val servers = parsed.obj("servers") ?: return emptyList()
        return servers.entries.mapNotNull { (name, value) ->
            val obj = value as? JsonObject ?: return@mapNotNull null
            val config = obj.obj("config") ?: JsonObject(emptyMap())
            McpServerDetail(
                name = name,
                config = config,
                scope = obj.str("scope") ?: "global",
                overridden = obj["overridden"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
                status = obj.obj("status")?.str("status"),
                statusError = obj.obj("status")?.str("error"),
            )
        }.sortedBy { it.name.lowercase() }
    }

    /** Tool list of one server (GET /mcp/:name/tools); empty while not connected. */
    fun mcpTools(name: String, directory: String): McpToolsResponse {
        val path = "mcp/${encode(name)}/tools?directory=${encQuery(directory)}"
        val parsed = Json.parseToJsonElement(get(path, Duration.ofSeconds(35)))
        if (parsed !is JsonObject) throw IOException("DevEco Code MCP tools returned an invalid response")
        val tools = (parsed["tools"] as? JsonArray)?.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val toolName = obj.str("name") ?: return@mapNotNull null
            val parameters = (obj["parameters"] as? JsonArray)?.mapNotNull { p ->
                val po = p as? JsonObject ?: return@mapNotNull null
                McpToolParameter(
                    po.str("name") ?: "",
                    po.str("description") ?: "",
                    po["required"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
                )
            } ?: emptyList()
            McpToolInfo(
                id = obj.str("id") ?: toolName,
                name = toolName,
                description = obj.str("description") ?: "",
                parameters = parameters,
            )
        } ?: emptyList()
        return McpToolsResponse(
            name = parsed.str("name") ?: name,
            status = parsed.obj("status")?.str("status"),
            statusError = parsed.obj("status")?.str("error"),
            tools = tools,
        )
    }

    /** Upsert a global MCP entry (PUT /mcp/:name): file write + immediate runtime connect. */
    fun putMcp(name: String, config: JsonObject, directory: String, timeoutSeconds: Long = 35): McpStatusInfo {
        require(name.isNotBlank()) { "MCP server name is required" }
        val body = buildJsonObject {
            put("config", config)
            put("scope", "global")
        }
        return sendMcpStatus(
            "mcp/${encode(name)}?directory=${encQuery(directory)}",
            "PUT",
            body,
            "MCP server save",
            timeoutSeconds,
        )
    }

    /** Enable flip (PUT /mcp/:name/enabled): the backend rewrites the boolean
     *  and re-connects enabled entries through mcp.add, so the HTTP timeout
     *  must follow the entry's own connect budget like putMcp/connectMcp. */
    fun setMcpEnabled(name: String, enabled: Boolean, directory: String, timeoutSeconds: Long = 35): McpStatusInfo {
        val body = buildJsonObject { put("enabled", enabled) }
        return sendMcpStatus(
            "mcp/${encode(name)}/enabled?directory=${encQuery(directory)}",
            "PUT",
            body,
            "MCP server enable toggle",
            timeoutSeconds,
        )
    }

    /** Delete a global MCP entry (DELETE /mcp/:name); idempotent, always true on success. */
    fun deleteMcp(name: String, directory: String): Boolean {
        val response = delete("mcp/${encode(name)}?scope=global&directory=${encQuery(directory)}")
        requireSuccess(response, "MCP server deletion")
        return response.body()?.trim()?.toBooleanStrictOrNull() == true
    }

    /** Manual reconnect (POST /mcp/:name/connect): forces enabled, waits for the result. */
    fun connectMcp(name: String, directory: String, timeoutSeconds: Long = 35) {
        postEmpty("mcp/${encode(name)}/connect?directory=${encQuery(directory)}", "MCP server connect", timeoutSeconds)
    }

    // ---- OAuth authentication (FR-8) ----

    /** Manual flow step 1 (POST /mcp/:name/auth): the authorization URL to open in the browser. */
    fun mcpAuthStart(name: String, directory: String, timeoutSeconds: Long = 30): McpAuthStartInfo {
        val request = newRequest(
            "mcp/${encode(name)}/auth?directory=${encQuery(directory)}",
            Duration.ofSeconds(timeoutSeconds),
        )
            .POST(HttpRequest.BodyPublishers.noBody())
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) {
            throw IOException(
                "DevEco Code MCP auth start returned HTTP ${response.statusCode()}: ${issuesText(response.body())}",
            )
        }
        val obj = runCatching { Json.parseToJsonElement(response.body() ?: "") }.getOrNull() as? JsonObject
        // Absent or blank = the backend's direct-connect branch (existing
        // shared credentials): no URL to open, reported as null for the
        // coordinator's "no new authorization needed" path — not an error.
        return McpAuthStartInfo(authorizationUrl = obj?.str("authorizationUrl"))
    }

    /** Manual flow step 2 (POST /mcp/:name/auth/callback): completes the flow with the user-pasted code;
     *  finishAuth also creates and stores the connection, so the caller passes the connect-class budget. */
    fun mcpAuthCallback(name: String, code: String, directory: String, timeoutSeconds: Long = 30): McpStatusInfo =
        sendMcpStatus(
            "mcp/${encode(name)}/auth/callback?directory=${encQuery(directory)}",
            "POST",
            buildJsonObject { put("code", code) },
            "MCP auth callback",
            timeoutSeconds,
        )

    /** Auto flow (POST /mcp/:name/auth/authenticate): the backend opens the system
     *  browser and the call waits for the local callback. The HTTP timeout must
     *  cover the FULL authorization window — the 30s default would abort while
     *  the user is still signing in (FR-8: ≥5 minutes). */
    fun mcpAuthenticate(
        name: String,
        directory: String,
        timeoutSeconds: Long = OAUTH_AUTH_TIMEOUT_SECONDS,
    ): McpStatusInfo {
        val request = newRequest(
            "mcp/${encode(name)}/auth/authenticate?directory=${encQuery(directory)}",
            Duration.ofSeconds(timeoutSeconds),
        ).POST(HttpRequest.BodyPublishers.noBody())
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) {
            throw IOException(
                "DevEco Code MCP authenticate returned HTTP ${response.statusCode()}: ${issuesText(response.body())}",
            )
        }
        val obj = runCatching { Json.parseToJsonElement(response.body() ?: "") }.getOrNull() as? JsonObject
        return McpStatusInfo(status = obj?.str("status") ?: "unknown", error = obj?.str("error"))
    }

    /** Cancel the pending authorization wait and clear saved credentials
     *  (DELETE /mcp/:name/auth); safe no-op for unknown names (v1.14). */
    fun mcpAuthRemove(name: String, directory: String) {
        requireSuccess(
            delete("mcp/${encode(name)}/auth?directory=${encQuery(directory)}"),
            "MCP auth removal",
        )
    }

    /** Like [sendJson] but surfaces the returned MCP status and 400 issue list. */
    private fun sendMcpStatus(
        path: String,
        method: String,
        body: JsonObject,
        operation: String,
        timeoutSeconds: Long = 30,
    ): McpStatusInfo {
        val request = newRequest(path, Duration.ofSeconds(timeoutSeconds))
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) {
            throw IOException(
                "DevEco Code $operation returned HTTP ${response.statusCode()}: ${issuesText(response.body())}",
            )
        }
        val parsed = runCatching { Json.parseToJsonElement(response.body() ?: "") }.getOrNull()
        val obj = parsed as? JsonObject
        return McpStatusInfo(
            status = obj?.str("status") ?: "unknown",
            error = obj?.str("error"),
        )
    }

    /** Best-effort readable failure text: joins `issues[]` when the backend sent them. */
    private fun issuesText(body: String?): String {
        val text = body?.trim().orEmpty()
        val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return text.take(500)
        val issues = (parsed["issues"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (issues.isEmpty()) return text.take(500)
        return issues.joinToString("\n")
    }

    fun skills(directory: String): List<SkillEntry> {
        val codePaths = paths(directory)
        val path = "skill/status?directory=${encQuery(directory)}"
        val response = get(path)
        val parsed = Json.parseToJsonElement(response)
        if (parsed !is JsonArray) return emptyList()
        return parsed.mapNotNull { item ->
            val value = item as? JsonObject ?: return@mapNotNull null
            val name = value.str("name") ?: return@mapNotNull null
            val location = value.str("location") ?: return@mapNotNull null
            val scope = when (value.str("scope")) {
                "project" -> SkillScope.PROJECT
                "global" -> SkillScope.GLOBAL
                "builtin" -> SkillScope.BUILTIN
                else -> skillScope(location, codePaths)
            }
            val enabled = value["enabled"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
            val bundled = value["bundled"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
            SkillEntry(name, value.str("description") ?: "", location, scope, enabled, value.str("content") ?: "", bundled)
        }.sortedBy { it.name }
    }

    fun setSkillEnabled(name: String, scope: SkillScope, enabled: Boolean, directory: String) {
        val body = buildJsonObject {
            put("scope", scope.name.lowercase())
            put("enabled", enabled)
        }
        sendJson(
            "skill/${encode(name)}?directory=${encQuery(directory)}",
            "PATCH",
            body,
            "skill preference update",
        )
    }

    fun paths(directory: String): CodePaths {
        val path = "path?directory=${encQuery(directory)}"
        val response = get(path)
        val parsed = Json.parseToJsonElement(response)
        if (parsed !is JsonObject) throw IOException("DevEco Code workspace paths returned an invalid response")
        return CodePaths(
            home = parsed.str("home"),
            config = parsed.str("config"),
            projectConfig = parsed.str("projectConfig"),
            worktree = parsed.str("worktree") ?: directory,
            directory = directory,
        )
    }

    // Lightweight readiness probe: GET /global/health (a few dozen bytes,
    // global scope). The HTTP sidecar answers as soon as it starts listening,
    // BEFORE per-directory instance bootstrap finishes — so a true return only
    // proves the port is up, not that directory data is ready. The settings
    // page polls this until the port binds, then does one real catalog GET
    // (whose 10s timeout absorbs the instance bootstrap). get() throws on
    // non-2xx (requireSuccess) and on ConnectException (port not listening),
    // so a clean return is the right boolean signal.
    //
    // Uses a 2s timeout instead of get()'s 10s: this is a fast yes/no on
    // port binding, not a data fetch. The unbound-port case fails instantly
    // (ConnectException), but if the sidecar binds then hangs (rare, but
    // possible during startup races / AV interference), the longer timeout
    // would multiply across the 3-attempt reload poll and could block the
    // modal Settings dialog for ~30s before ERROR. 2s caps each probe at a
    // fraction of that and still tolerates a briefly slow bind.
    fun isHealthy(): Boolean = try {
        get("global/health", Duration.ofSeconds(2))
        true
    } catch (_: Exception) {
        false
    }

    fun models(directory: String): List<ModelInfo> {
        val path = "provider?directory=${encQuery(directory)}"
        val response = get(path)
        val parsed = Json.parseToJsonElement(response)
        if (parsed !is JsonObject) return emptyList()
        val providers = parsed.array("all") ?: return emptyList()
        val connectedIds = parsed.array("connected").orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .toSet()
        if (connectedIds.isEmpty()) return emptyList()
        val result = providers.mapNotNull { item ->
            val provider = item as? JsonObject ?: return@mapNotNull null
            val providerId = provider.str("id") ?: return@mapNotNull null
            if (providerId !in connectedIds) return@mapNotNull null
            // Only show models from providers that actually have an API
            // key stored in auth.json. The "connected" array includes all
            // providers with config definitions regardless of auth — a
            // provider whose key was deleted (e.g. via resetApiKey) is
            // still in "connected" but has no "key" field. EXCEPTION: the
            // built-in deveco provider uses OAuth (not API key) and is
            // always connected — its models should always be shown even
            // if the "key" field is not present (e.g. during a backend
            // reload race where the OAuth token hasn't been refreshed).
            val isBuiltin = providerId.equals("deveco", ignoreCase = true)
            // A provider is authenticated when it has a top-level "key"
            // (sourced from auth.json/env) OR an options.apiKey (sourced
            // directly from a deveco.json config entry). Without the
            // options.apiKey check, models configured only in the config
            // file disappear from the dropdown after IDE restart.
            val optionsApiKey = provider.obj("options")?.str("apiKey")
            val hasKey = provider.str("key") != null || optionsApiKey != null
            if (!hasKey && !isBuiltin) return@mapNotNull null
            val providerName = provider.str("name") ?: providerId
            val source = provider.str("source") ?: "custom"
            val models = provider.obj("models") ?: return@mapNotNull null
            // Group by the DevEco provider entry id (e.g. "deveco"), not the
            // model's upstream providerID field, otherwise built-in DevEco
            // models get misclassified as custom and vanish from the built-in group.
            models.entries.map { (key, value) ->
                val model = value as? JsonObject
                val modelId = model?.str("id") ?: key
                val modelName = model?.str("name") ?: modelId
                ModelInfo(providerId, providerName, modelId, modelName, source, model?.details())
            }
        }.flatten()
        return result.sortedWith(
            compareBy<ModelInfo> { providerRank(it) }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.providerName }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.modelName }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.modelId },
        )
    }

    fun availableProviders(directory: String): List<ProviderInfo> {
        val payload = providerPayload(directory)
        val providers = payload.array("all") ?: run {
            return emptyList()
        }
        val connected = payload.array("connected").orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .toSet()
        return providers.mapNotNull { item ->
            val provider = item as? JsonObject ?: return@mapNotNull null
            val id = provider.str("id") ?: return@mapNotNull null
            // Exclude the built-in deveco provider — it is always connected and
            // not something the user adds "via provider".
            if (id.equals("deveco", ignoreCase = true)) return@mapNotNull null
            val name = provider.str("name") ?: id
            val baseUrl = provider.obj("options")?.str("baseURL")
            val modelCount = provider.obj("models")?.size ?: 0
            // hasAuth must reflect whether an API key is actually stored in
            // auth.json, NOT just whether the provider has a config entry.
            // The backend's toPublicInfo masks the "key" field (e.g.
            // "mas****ed") when auth is present, or omits it entirely when
            // the provider has no stored key. The "connected" array only
            // reflects config presence (provider has models in config), so
            // checking id in connected alone would show providers as
            // "connected" even after their API key was deleted.
            // hasAuth must reflect whether an API key is actually stored in
            // auth.json OR configured directly in the config file under
            // options.apiKey. Config-only providers never receive a
            // top-level "key" field (that is only assigned for env/auth.json
            // sourced keys), so without checking options.apiKey they would
            // be reported as disconnected and their models would be filtered
            // out of the dropdown after IDE restart.
            val optionsApiKey = provider.obj("options")?.str("apiKey")
            val hasAuth = id in connected && (provider.str("key") != null || optionsApiKey != null)
            ProviderInfo(id, name, baseUrl, modelCount, hasAuth)
        }.sortedWith(
            compareBy<ProviderInfo> { it.name.lowercase() }
                .thenBy { it.id.lowercase() },
        )
    }

    fun availableProviderModels(providerId: String, directory: String): List<ProviderModelInfo> {
        val payload = providerPayload(directory)
        val providers = payload.array("all") ?: return emptyList()
        for (item in providers) {
            val provider = item as? JsonObject ?: continue
            if (provider.str("id") != providerId) continue
            val models = provider.obj("models") ?: return emptyList()
            return models.entries.mapNotNull { (key, value) ->
                val model = value as? JsonObject
                val modelId = model?.str("id") ?: key
                val modelName = model?.str("name") ?: modelId
                ProviderModelInfo(modelId, modelName)
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        }
        return emptyList()
    }

    fun modelContextLimit(providerId: String, modelId: String, directory: String): Long? =
        parseModelContextLimit(providerPayload(directory), providerId, modelId)

    internal fun parseModelContextLimit(response: String, providerId: String, modelId: String): Long? {
        val parsed = Json.parseToJsonElement(response) as? JsonObject ?: return null
        return parseModelContextLimit(parsed, providerId, modelId)
    }

    private fun parseModelContextLimit(payload: JsonObject, providerId: String, modelId: String): Long? {
        val provider = payload.array("all").orEmpty()
            .mapNotNull { it as? JsonObject }
            .firstOrNull { it.str("id") == providerId }
            ?: return null
        val models = provider.obj("models") ?: return null
        val model = models[modelId] as? JsonObject
            ?: models.values.mapNotNull { it as? JsonObject }
                .firstOrNull { it.str("id") == modelId }
            ?: return null
        return model.obj("limit")?.get("context")?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
    }

    fun connectProvider(
        providerId: String,
        apiKey: String?,
        directory: String,
        models: List<ProviderModelInfo> = emptyList(),
    ) {
        require(providerId.isNotBlank()) { "Provider is required" }

        // Store the API key BEFORE updating config so the backend has it
        // when the instance reloads and builds provider state.
        if (apiKey != null) {
            require(apiKey.isNotBlank()) { "API key is required" }
            val auth = buildJsonObject {
                put("type", "api")
                put("key", apiKey)
            }
            sendJson("auth/${encode(providerId)}", "PUT", auth, "provider authentication")
        }

        // Send provider definition via PATCH global/config.
        // For built-in providers (in models.dev catalog), do NOT write npm —
        // the backend falls back to modelsDev[providerID].npm which is the
        // correct SDK (e.g. @ai-sdk/anthropic). Writing @ai-sdk/openai-compatible
        // would override the correct SDK and break non-OpenAI-compatible APIs.
        val modelsObj = buildJsonObject {
            for (model in models) {
                put(
                    model.id,
                    buildJsonObject {
                        put("id", model.id)
                        put("name", model.name)
                    },
                )
            }
        }
        val definition = buildJsonObject {
            put("models", modelsObj)
        }
        val currentDisabled = globalDisabledProviders()
        val disabledAgain = buildJsonArray {
            for (item in currentDisabled) {
                val name = (item as? JsonPrimitive)?.contentOrNull
                if (name != providerId) add(item)
            }
        }
        val config = buildJsonObject {
            put("provider", buildJsonObject { put(providerId, definition) })
            put("disabled_providers", disabledAgain)
        }
        sendJson("global/config", "PATCH", config, "provider configuration")

        // The light refresh is load-bearing here, unlike addCustomProvider:
        // the auth read-back verification below reads the instance's
        // config-derived provider cache, and the PATCH route's refresh is
        // detached (background) with no ordering guarantee — only this
        // synchronous invalidation makes the verification observe the
        // current auth.json state.
        refreshConfig(directory)

        // Verify the auth actually persisted. When apiKey=null, the PUT /auth
        // was skipped, but the auth might not be in the current auth.json
        // (e.g., after a mode switch from DEFAULT to DEVECO-STUDIO, the auth
        // was stored in the old path but the new path's auth.json doesn't
        // have it). This check catches that case and gives the user a clear
        // error.
        if (apiKey == null) {
            val providers = availableProviders(directory)
            val provider = providers.firstOrNull { it.id == providerId }
            if (provider == null || !provider.hasAuth) {
                throw IOException(
                    "API key for '$providerId' was not found in the backend after reload. " +
                        "This can happen after an IDE restart if the auth storage path changed. " +
                        "Please re-enter the API key in the model settings dialog.",
                )
            }
        }
    }

    fun storeApiKey(providerId: String, apiKey: String) {
        require(providerId.isNotBlank() && apiKey.isNotBlank()) { "Provider and API key are required" }
        val auth = buildJsonObject {
            put("type", "api")
            put("key", apiKey)
        }
        sendJson("auth/${encode(providerId)}", "PUT", auth, "provider authentication (post-reload restore)")
    }

    fun deleteProviderModel(providerId: String, modelId: String, directory: String) {
        require(providerId.isNotBlank() && modelId.isNotBlank()) { "Provider and model ID are required" }
        val response =
            delete("provider/${encode(providerId)}/models/${encode(modelId)}?directory=${encQuery(directory)}")
        requireSuccess(response, "model deletion")
    }

    fun deleteAuthentication(providerId: String) {
        require(providerId.isNotBlank()) { "Provider is required" }
        val response = delete("auth/${encode(providerId)}")
        // 404 is OK — auth was already removed (e.g. by resetApiKey or a
        // previous apply). No need to throw or dispose the instance.
        if (response.statusCode() == 404) return
        requireSuccess(response, "authentication deletion")
    }

    fun addCustomProvider(provider: CustomProvider, directory: String) {
        require(
            provider.id.isNotBlank() && provider.name.isNotBlank() &&
                provider.baseUrl.isNotBlank() && provider.models.isNotEmpty(),
        ) {
            "Provider ID, name, Base URL, and at least one model are required"
        }
        var credential = provider.apiKey?.trim() ?: ""
        var environment: String? = null
        if (credential.startsWith("{env:") && credential.endsWith("}")) {
            environment = credential.substring(5, credential.length - 1).trim()
            credential = ""
        }
        if (credential.isNotBlank()) {
            val auth = buildJsonObject {
                put("type", "api")
                put("key", credential)
            }
            sendJson("auth/${encode(provider.id)}", "PUT", auth, "provider authentication")
        }
        val models = buildJsonObject {
            for (model in provider.models) put(model.id, buildJsonObject { put("name", model.name) })
        }
        val options = buildJsonObject {
            put("baseURL", provider.baseUrl)
            if (provider.headers.isNotEmpty()) {
                put("headers", buildJsonObject { provider.headers.forEach { (k, v) -> put(k, v) } })
            }
        }
        val definition = buildJsonObject {
            put("npm", provider.apiNpm)
            put("name", provider.name)
            if (!environment.isNullOrBlank()) {
                put("env", buildJsonArray { add(JsonPrimitive(environment)) })
            }
            put("options", options)
            put("models", models)
        }
        val disabledAgain = buildJsonArray {
            for (item in globalDisabledProviders()) {
                val name = (item as? JsonPrimitive)?.contentOrNull
                if (name != provider.id) add(item)
            }
        }
        val config = buildJsonObject {
            put("provider", buildJsonObject { put(provider.id, definition) })
            put("disabled_providers", disabledAgain)
        }
        sendJson("global/config", "PATCH", config, "custom provider configuration")
        // No refreshConfig here: this provider-domain PATCH makes the backend
        // refresh its instance caches detached, and every caller (Apply's and
        // the rollback's refreshInstanceConfig) refreshes once after the whole
        // batch — a per-write refresh only multiplied config.updated events.
    }

    fun deleteProvider(providerId: String, directory: String) {
        require(providerId.isNotBlank()) { "Provider is required" }

        // Delete auth
        val authResponse = delete("auth/${encode(providerId)}")
        if (authResponse.statusCode() != 404) {
            requireSuccess(authResponse, "provider auth removal")
        }

        // Delete the provider definition from config via the dedicated
        // DELETE endpoint. This directly removes the provider key from the
        // config file (no merge-patch null residue) and also cleans up
        // disabled_providers / enabled_providers entries.
        val deleteResponse = delete("provider/${encode(providerId)}?directory=${encQuery(directory)}")
        requireSuccess(deleteResponse, "provider deletion")
    }

    fun disposeInstance(directory: String) {
        postEmpty("instance/dispose?directory=${encQuery(directory)}", "project instance reload")
    }

    // Light alternative to disposeInstance: refreshes only the backend's
    // config-derived caches (provider/model/skill data) without tearing the
    // instance down, so in-flight sessions, pending permission asks, and
    // MCP/LSP clients keep running. The backend rebuilds the caches before
    // responding, so the next read already reflects config/auth writes.
    // A backend predating this endpoint must fall back to the full dispose
    // so the config change still applies instead of surfacing a misleading
    // "reload failed" error after an already-successful write. The old
    // backend's SPA catch-all answers unmatched paths with 200 text/html
    // (index.html), not 404 — treat both shapes as endpoint-missing, or the
    // HTML answer would pass requireSuccess and silently refresh nothing.
    fun refreshConfig(directory: String) {
        val response = postEmptyRaw("instance/refresh-config?directory=${encQuery(directory)}")
        if (response.statusCode() == 404 || isHtmlResponse(response)) {
            log.info("refresh-config endpoint missing (old backend), falling back to instance dispose")
            disposeInstance(directory)
            return
        }
        requireSuccess(response, "project instance config refresh")
    }

    /** True for the SPA catch-all's index.html answer (see [refreshConfig]). */
    private fun isHtmlResponse(response: HttpResponse<String>): Boolean =
        response.headers().firstValue("Content-Type").orElse("").contains("text/html", ignoreCase = true)

    private fun providerPayload(directory: String): JsonObject {
        val path = "provider?directory=${encQuery(directory)}"
        val response = get(path)
        val parsed = Json.parseToJsonElement(response)
        return parsed as? JsonObject ?: buildJsonObject {}
    }

    private fun disabledProviders(directory: String): JsonArray {
        val path = "config?directory=${encQuery(directory)}"
        val response = get(path)
        val parsed = Json.parseToJsonElement(response)
        if (parsed !is JsonObject) return JsonArray(emptyList())
        return parsed["disabled_providers"] as? JsonArray ?: JsonArray(emptyList())
    }

    private fun globalDisabledProviders(): JsonArray {
        val response = get("global/config")
        val parsed = Json.parseToJsonElement(response)
        if (parsed !is JsonObject) return JsonArray(emptyList())
        return parsed["disabled_providers"] as? JsonArray ?: JsonArray(emptyList())
    }

    // Returns provider IDs that have an explicit "npm" field in the raw global
    // config — these are custom providers created via addCustomProvider (which
    // writes the selected protocol's SDK id as npm, defaulting to
    // @ai-sdk/openai-compatible). Built-in providers connected via
    // connectProvider only write "models" to the config; their npm comes from
    // the models.dev catalog at runtime, so it is absent from the raw config.
    // This is the single-source-of-truth way to distinguish custom providers
    // from built-in ones without a client-side registry.
    fun customProviderIds(): Set<String> {
        val response = get("global/config")
        val parsed = Json.parseToJsonElement(response) as? JsonObject ?: return emptySet()
        val providers = parsed.obj("provider") ?: return emptySet()
        return providers.entries.mapNotNull { (id, def) ->
            val defObj = def as? JsonObject ?: return@mapNotNull null
            if (defObj.str("npm") != null) id else null
        }.toSet()
    }

    // Map of provider id → npm for providers whose raw global config
    // definition carries an explicit `npm` field. This is the authoritative
    // protocol of a custom provider: the plugin's own registry can lag behind
    // hand edits of the config, and npm values outside the dialog's known
    // protocols (e.g. a hand-edited @ai-sdk/groq) must be preserved through
    // edit/rebuild flows instead of being silently rewritten to the default.
    fun customProviderNpms(): Map<String, String> {
        val response = get("global/config")
        val parsed = Json.parseToJsonElement(response) as? JsonObject ?: return emptyMap()
        val providers = parsed.obj("provider") ?: return emptyMap()
        return providers.entries.mapNotNull { (id, def) ->
            val defObj = def as? JsonObject ?: return@mapNotNull null
            defObj.str("npm")?.let { npm -> id to npm }
        }.toMap()
    }

    /**
     * Single choke point for outgoing requests: the auth header is injected
     * here and nowhere else. The JDK HttpClient has no default-headers or
     * interceptor hook, so client-construction-time injection is not possible.
     * The language header is read per request so an IDE locale change is picked
     * up without restarting the backend.
     */
    private fun newRequest(path: String, timeout: Duration): HttpRequest.Builder {
        val request = HttpRequest.newBuilder(baseUri.resolve(path))
            .timeout(timeout)
            .header("Accept", "application/json")
            .header(CLIENT_LANGUAGE_HEADER, MyMessageBundle.cloudLanguage())
        authorization?.let { request.header("Authorization", it) }
        return request
    }

    private fun get(path: String): String = get(path, Duration.ofSeconds(10))

    private fun get(path: String, timeout: Duration): String {
        val request = newRequest(path, timeout).GET()
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        requireSuccess(response, "DevEco Code request")
        return response.body()
    }

    /**
     * Long-lived SSE request. The timeout bounds the header wait only — verified
     * against a live stream: a 5s timeout leaves a 30s+ heartbeat stream intact.
     * Without it, a server that accepts the connection but never answers would
     * park this thread forever while [GlobalEventStream] still had no stream to
     * close.
     */
    internal fun openEventStream(): InputStream {
        val request = newRequest("global/event", Duration.ofMillis(EVENT_HEADERS_TIMEOUT_MS)).GET()
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() !in 200..299) {
            runCatching { response.body()?.close() }
            throw IOException("DevEco Code global event stream returned HTTP ${response.statusCode()}")
        }
        return response.body()
    }

    /** See [GlobalEventStream]: one reader thread with reconnect and resync. */
    internal fun openGlobalEventStream(
        onStatus: (directory: String, sessionId: String, status: SessionStatusInfo) -> Unit,
        onTitle: (directory: String, sessionId: String, title: String) -> Unit,
        onResync: () -> Unit,
        onConfigUpdated: (directory: String) -> Unit,
        onVcsUpdated: (directory: String) -> Unit,
        onVcsIndexUpdated: (directory: String) -> Unit,
    ): GlobalEventStream {
        val stream =
            GlobalEventStream(onStatus, onTitle, onResync, onConfigUpdated, onVcsUpdated, onVcsIndexUpdated)
        stream.start()
        return stream
    }

    private fun sendJson(path: String, method: String, body: JsonObject, operation: String, timeoutSeconds: Long = 30) {
        sendJsonForResult(path, method, body, operation, timeoutSeconds)
    }

    private fun sendJsonForResult(
        path: String,
        method: String,
        body: JsonObject,
        operation: String,
        timeoutSeconds: Long = 30,
    ): String {
        val request = newRequest(path, Duration.ofSeconds(timeoutSeconds))
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        requireSuccess(response, operation)
        return response.body()
    }

    private fun postEmpty(path: String, operation: String, timeoutSeconds: Long = 30) {
        requireSuccess(postEmptyRaw(path, timeoutSeconds), operation)
    }

    /** Raw POST; callers decide how to treat the status (refreshConfig falls back on 404). */
    private fun postEmptyRaw(path: String, timeoutSeconds: Long = 30): HttpResponse<String> {
        val request = newRequest(path, Duration.ofSeconds(timeoutSeconds))
            .POST(HttpRequest.BodyPublishers.noBody())
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    }

    /** Raw DELETE; callers decide how to treat the status (deleteProvider tolerates 404). */
    private fun delete(path: String): HttpResponse<String> {
        val request = newRequest(path, Duration.ofSeconds(30)).DELETE()
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    }

    private fun requireSuccess(response: HttpResponse<String>, operation: String) {
        if (response.statusCode() in 200..299) return
        var detail = response.body()?.trim() ?: ""
        if (detail.length > 500) detail = detail.substring(0, 500) + "…"
        if (response.statusCode() == 409) {
            throw HttpConflictException(
                "DevEco Code $operation reported a conflict" +
                    (if (detail.isBlank()) "" else ": $detail"),
            )
        }
        val message =
            "DevEco Code $operation returned HTTP ${response.statusCode()}" +
                (if (detail.isBlank()) "" else ": $detail")
        if (response.statusCode() in setOf(400, 404)) throw HttpStatusException(response.statusCode(), message)
        throw IOException(message)
    }

    private fun skillScope(location: String, paths: CodePaths): SkillScope {
        val skill = try {
            Path.of(location).toAbsolutePath().normalize()
        } catch (_: InvalidPathException) {
            return SkillScope.BUILTIN
        }
        val home = normalizedPath(paths.home)
        val config = normalizedPath(paths.config)
        // User-managed global skills live under <config>/skills; this is the
        // only path that stays manageable GLOBAL. Everything the previous
        // "global" scope matched is read-only built-in (see below).
        config?.resolve("skills")?.let { configSkills ->
            if (isWithin(skill, configSkills)) return SkillScope.GLOBAL
        }
        if (isWithin(skill, normalizedPath(paths.projectConfig))) return SkillScope.PROJECT
        // Built-in: the remaining paths the previous "global" scope matched.
        // Conditions are intentionally identical to before so the built-in set
        // neither expands into project paths nor shrinks (home/.claude/skills,
        // home/.agents/skills, the broad <config> fallback, and the CLI bundle).
        if (isWithin(skill, config)) return SkillScope.BUILTIN
        if (home != null) {
            if (skill.startsWith(home.resolve(".claude").resolve("skills")) ||
                skill.startsWith(home.resolve(".agents").resolve("skills"))
            ) {
                return SkillScope.BUILTIN
            }
        }
        // Project: unchanged from before — anything under the project working
        // directory or its worktree (which covers <worktree>/.deveco/skills).
        if (isWithin(skill, normalizedPath(paths.directory))) return SkillScope.PROJECT
        val worktree = normalizedPath(paths.worktree)
        if (worktree != null && worktree != home && skill.startsWith(worktree)) return SkillScope.PROJECT
        return SkillScope.BUILTIN
    }

    private fun isWithin(skill: Path, root: Path?): Boolean {
        if (root == null) return false
        return skill.startsWith(root)
    }

    private fun normalizedPath(value: String?): Path? {
        if (value.isNullOrBlank()) return null
        return runCatching { Path.of(value).toAbsolutePath().normalize() }.getOrNull()
    }

    private fun providerRank(model: ModelInfo): Int {
        val normalized = model.providerName.replace(" ", "").replace("-", "")
        return if (model.providerId.equals("opencode", ignoreCase = true) ||
            normalized.equals("devecocode", ignoreCase = true)
        ) {
            0
        } else {
            1
        }
    }

    private fun JsonObject.str(key: String): String? = this[key]
        ?.takeIf { it is JsonPrimitive }?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.array(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    private fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private fun JsonObject.details(): ModelDetails {
        val limit = obj("limit")
        val cost = obj("cost")
        val capabilities = obj("capabilities")
        return ModelDetails(
            contextLimit = limit?.long("context"),
            inputLimit = limit?.long("input"),
            outputLimit = limit?.long("output"),
            inputCost = cost?.double("input"),
            outputCost = cost?.double("output"),
            cacheReadCost = cost?.obj("cache")?.double("read"),
            cacheWriteCost = cost?.obj("cache")?.double("write"),
            releaseDate = str("release_date"),
            reasoning = capabilities?.bool("reasoning") ?: false,
            toolCall = capabilities?.bool("toolcall") ?: false,
            attachment = capabilities?.bool("attachment") ?: false,
            inputModalities = capabilities?.obj("input")?.modalities().orEmpty(),
            outputModalities = capabilities?.obj("output")?.modalities().orEmpty(),
        )
    }

    private fun JsonObject.modalities(): List<String> =
        listOf("text", "image", "audio", "video", "pdf").filter { bool(it) }

    /** Blanks an inline `data:` URI (base64 media body) while keeping the part's other fields. */
    private fun JsonObject.withoutInlineDataUri(): JsonObject {
        val url = str("url") ?: return this
        if (!url.startsWith("data:")) return this
        return JsonObject(toMutableMap().apply { put("url", JsonPrimitive("")) })
    }

    /**
     * Reader for /global/event. One daemon thread owns the connection and its
     * reconnection; a watchdog closes a stream that stops heartbeating so a
     * half-dead socket cannot masquerade as live. Only session.status,
     * session.updated, config.updated, vcs.updated, and vcs.index.updated
     * events are forwarded — everything else is dropped
     * without logging.
     */
    internal inner class GlobalEventStream(
        private val onStatus: (directory: String, sessionId: String, status: SessionStatusInfo) -> Unit,
        private val onTitle: (directory: String, sessionId: String, title: String) -> Unit,
        private val onResync: () -> Unit,
        private val onConfigUpdated: (directory: String) -> Unit,
        private val onVcsUpdated: (directory: String) -> Unit,
        private val onVcsIndexUpdated: (directory: String) -> Unit,
    ) {
        private val closed = AtomicBoolean(false)
        private val lastAliveAt = AtomicLong(System.currentTimeMillis())
        private val current = AtomicReference<InputStream>()
        private val watchdog = AppExecutorUtil.getAppScheduledExecutorService()
            .scheduleWithFixedDelay({ closeIfStale() }, HEARTBEAT_GRACE_MS, HEARTBEAT_GRACE_MS, TimeUnit.MILLISECONDS)
        private val reader = Thread(::readLoop, "deveco-global-event-stream").apply { isDaemon = true }

        fun start() {
            reader.start()
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            watchdog.cancel(false)
            runCatching { current.get()?.close() }
            reader.interrupt()
        }

        private fun closeIfStale() {
            if (closed.get()) return
            if (System.currentTimeMillis() - lastAliveAt.get() <= HEARTBEAT_GRACE_MS) return
            runCatching { current.get()?.close() }
        }

        private fun readLoop() {
            var backoff = RECONNECT_BASE_MS
            while (!closed.get()) {
                try {
                    openEventStream().use { input ->
                        current.set(input)
                        // close() may have run while the request was in flight;
                        // its current.get() was null then, so re-check here.
                        if (closed.get()) return@use
                        lastAliveAt.set(System.currentTimeMillis())
                        backoff = RECONNECT_BASE_MS
                        onResync()
                        input.bufferedReader().useLines { lines ->
                            for (line in lines) {
                                if (closed.get()) break
                                lastAliveAt.set(System.currentTimeMillis())
                                if (line.startsWith("data:")) handle(line.substring(5).trim())
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (closed.get()) return
                    log.debug("Global event stream dropped, reconnecting in ${backoff}ms", e)
                } finally {
                    current.set(null)
                }
                if (closed.get()) return
                try {
                    Thread.sleep(backoff)
                } catch (e: InterruptedException) {
                    return
                }
                backoff = minOf(backoff * 2, RECONNECT_MAX_MS)
            }
        }

        private fun handle(payload: String) {
            val envelope = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return
            val event = envelope.obj("payload") ?: return
            val directory = envelope.str("directory") ?: return
            when (event.str("type")) {
                "session.status" -> {
                    val properties = event.obj("properties") ?: return
                    val sessionId = properties.str("sessionID") ?: return
                    val statusObj = properties.obj("status") ?: return
                    val type = statusObj.str("type") ?: return
                    val info = SessionStatusInfo(
                        type = type,
                        attempt = (statusObj["attempt"] as? JsonPrimitive)?.intOrNull,
                        message = statusObj.str("message"),
                        next = (statusObj["next"] as? JsonPrimitive)?.longOrNull,
                    )
                    onStatus(directory, sessionId, info)
                }
                "session.updated" -> {
                    val properties = event.obj("properties") ?: return
                    val sessionId = properties.str("sessionID") ?: return
                    val title = properties.obj("info")?.str("title") ?: return
                    onTitle(directory, sessionId, title)
                }

                // Config/skill data changed for a directory (provider, model,
                // auth, or skill changes from any client). The backend has
                // already refreshed its caches; this only lets attached
                // projects refresh their UI state.
                "config.updated" -> onConfigUpdated(directory)

                // A ref or HEAD change may have come from another client or a
                // terminal. The backend invalidated its caches; refresh any
                // visible changes view for this directory.
                "vcs.updated" -> onVcsUpdated(directory)

                // A terminal-stage/reset changed .git/index only. Branch and
                // committed history did not move, so only index-derived
                // ranges need invalidation.
                "vcs.index.updated" -> onVcsIndexUpdated(directory)
            }
        }
    }

    companion object {
        private val log = Logger.getInstance(DevEcoHttpApi::class.java)
        private const val CLIENT_LANGUAGE_HEADER = "x-opencode-language"

        private fun encQuery(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

        private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

        /**
         * Testable core of [lastAssistantCreditError]: the newest-first message page
         * (limit=1) holds the turn's last word; return its error message only
         * when that newest message is an assistant message carrying an error.
         */
        internal fun parseLastAssistantError(body: String): ParsedAssistantError? {
            val parsed = runCatching { Json.parseToJsonElement(body) }.getOrNull() ?: return null
            val newest = (parsed as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
            val info = newest["info"] as? JsonObject ?: return null
            if ((info["role"] as? JsonPrimitive)?.contentOrNull != "assistant") return null
            val data = (info["error"] as? JsonObject)?.get("data") as? JsonObject ?: return null
            return ParsedAssistantError(
                (data["message"] as? JsonPrimitive)?.contentOrNull ?: return null,
                (data["responseBody"] as? JsonPrimitive)?.contentOrNull,
                (info["parentID"] as? JsonPrimitive)?.contentOrNull,
            )
        }

        internal data class ParsedAssistantError(
            val message: String,
            val responseBody: String?,
            val parentID: String? = null,
        )

        // Gateway `code`s that name the same failure as a credit `type`. The gateway moved
        // some credit failures onto `code` (`insufficient_credit`) or the raw
        // `CreditExhausted` alias, so both fold onto the canonical type; every IntelliJ
        // entry point (snapshot projection, turn-end read-back, update routing) then agrees
        // with the TUI and ACP classification.
        //
        // Sync points: `gatewayErrorType` in packages/opencode/src/acp/event.ts and
        // `CREDIT_CODE_KINDS` in packages/opencode/src/provider/error.ts.
        private val CREDIT_ERROR_TYPE_ALIASES = mapOf(
            "insufficient_credit" to "CreditInsufficient",
            "CreditExhausted" to "CreditInsufficient",
        )

        /**
         * Normalized gateway error type of a `responseBody`, or null when the body carries
         * neither `error.type` nor `error.code`.
         *
         * `type` is the current field; a body that predates it (notably the credit
         * failures) only carries `error.code`, which would otherwise leave the same failure
         * as a credit card in the TUI and a generic error in the IDE.
         */
        internal fun gatewayErrorType(responseBody: String): String? = runCatching {
            val error = (Json.parseToJsonElement(responseBody) as? JsonObject)?.get("error") as? JsonObject
            val token = (error?.get("type") as? JsonPrimitive)?.contentOrNull
                ?: (error?.get("code") as? JsonPrimitive)?.contentOrNull
            token?.let(CREDIT_ERROR_TYPE_ALIASES::get) ?: token
        }.getOrNull()

        internal fun sessionPath(sessionId: String, directory: String): String =
            "session/${encode(sessionId)}?directory=${encQuery(directory)}"

        /**
         * Reconstructs the two sides of a unified patch for session diff and tool fallback views.
         * The backend joins patch records with LF, so a CR retained from split('\n') is file content.
         */
        internal fun patchTexts(patch: String?): Pair<String?, String?> {
            if (patch.isNullOrBlank()) return null to null
            val before = StringBuilder()
            val after = StringBuilder()
            var hunk = false
            var previous = 0.toChar()
            for (line in patch.split('\n')) {
                val structural = line.removeSuffix("\r")
                if (structural.startsWith("@@")) {
                    hunk = true
                    previous = 0.toChar()
                    continue
                }
                if (!hunk) continue
                if (structural == "\\ No newline at end of file") {
                    if ((previous == ' ' || previous == '-') && before.isNotEmpty()) before.setLength(before.length - 1)
                    if ((previous == ' ' || previous == '+') && after.isNotEmpty()) after.setLength(after.length - 1)
                    continue
                }
                if (line.isEmpty()) continue
                previous = line[0]
                val text = line.substring(1)
                if (previous == ' ' || previous == '-') before.append(text).append('\n')
                if (previous == ' ' || previous == '+') after.append(text).append('\n')
            }
            if (!hunk) return null to null
            return before.toString() to after.toString()
        }

        // The server heartbeats every 10s; two missed beats mean the socket lies.
        private const val HEARTBEAT_GRACE_MS = 30_000L
        private const val RECONNECT_BASE_MS = 1_000L
        private const val RECONNECT_MAX_MS = 15_000L

        /** FR-8: the authenticate call waits for the user to finish the browser
         *  authorization. The backend's own callback window is 300s and only
         *  starts after its startAuth round trip — which itself pays the
         *  connect-class budget, and a custom entry timeout can push that
         *  past 30s — so the client must stay the later clock with headroom
         *  for all of it: 360s. */
        private const val OAUTH_AUTH_TIMEOUT_SECONDS = 360L

        private const val EVENT_HEADERS_TIMEOUT_MS = 30_000L
        private const val SESSION_PAGE_LIMIT = 1000
        private const val TRANSCRIPT_MESSAGE_LIMIT = 200
        private const val TRANSCRIPT_FIELD_LIMIT = 4000
        private val TRANSCRIPT_JSON = Json { prettyPrint = true }

        private val NO_PROXY_SELECTOR = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {}
        }
    }
}
