package org.deveco.code.session.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.toolItemFrom
import org.deveco.code.session.ui.messages.SubagentState

/**
 * Project-level read model for subagent transcripts. Every child session is
 * one [ConversationThread] (id = child session, parentThreadId = owner): the
 * child thread is the sole stateful holder of that transcript, loaded and
 * cached here and released with its owner. Visibility-scoped refresh and the
 * stop actions also route through this store, so no view needs to reach into
 * a session controller for subagent business.
 */
@Service(Service.Level.PROJECT)
class SubagentStore(private val project: Project) : Disposable {

    private val cache = SubagentTranscriptCache()

    /** The child's cached transcript, if any view opened it. Read-only. */
    internal fun transcript(childSessionId: String): ChildTranscript? = cache.transcript(childSessionId)

    /** Get-or-create the child's thread, kicking its first transcript load. */
    internal fun openTranscript(childSessionId: String, owner: ConversationThread?): ChildTranscript {
        val existed = cache.transcript(childSessionId) != null
        val entry = cache.ensure(childSessionId, owner?.id)
        loadTranscript(childSessionId, owner, silent = existed)
        return entry
    }

    /**
     * Fetches and applies the child transcript. A silent load keeps prior
     * content on failure; the first load surfaces the error.
     */
    internal fun loadTranscript(childSessionId: String, owner: ConversationThread?, silent: Boolean = true) {
        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val result = runCatching { service().sessionTranscript(childSessionId) }
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                cache.applyTranscript(childSessionId, owner, result, silent)
            }
        }
    }

    /** Stops a running subagent; HTTP abort reaches child sessions, ACP cancel does not. */
    internal fun stop(childSessionId: String) {
        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            runCatching { service().abortSession(childSessionId) }
            // A child the backend already settled emits no idle event, so a stop on
            // its stale running card would otherwise change nothing; the reconcile
            // probe converges such not-busy children with one final-state read.
            service().reconcileBackgroundCards(setOf(childSessionId))
        }
    }

    /** Stops every running subagent of the owner. */
    internal fun stopAll(owner: ConversationThread) {
        owner.subagentListItems()
            .filter { owner.subagentDisplayState(it) == SubagentState.RUNNING }
            .forEach { item -> owner.subagentChildId(item)?.let(::stop) }
    }

    /** The owner session closed: its children's threads are never reused. */
    internal fun releaseOwner(ownerSessionId: String) {
        cache.releaseOwner(ownerSessionId)
    }

    private fun service() = project.getService(AcpClientService::class.java)

    override fun dispose() {
        cache.clear()
    }

    companion object {
        fun getInstance(project: Project): SubagentStore = project.getService(SubagentStore::class.java)
    }
}

/** One child's transcript: the thread plus fetch bookkeeping. */
internal class ChildTranscript(val thread: ConversationThread) {
    var loading by mutableStateOf(true)
        internal set
    var error by mutableStateOf<String?>(null)
        internal set
    var messageCount by mutableIntStateOf(0)
        internal set
    var truncated by mutableStateOf(false)
        internal set
    var startedAt by mutableLongStateOf(0L)
        internal set
}

/**
 * Pure child-transcript cache: child threads and their fetch bookkeeping, with
 * no platform dependencies — the fetch itself, the stop actions, and the
 * owner-release triggers live in [SubagentStore].
 */
internal class SubagentTranscriptCache {
    private val children = LinkedHashMap<String, ChildTranscript>()

    /** The child's cached transcript, if one was opened. */
    fun transcript(childSessionId: String): ChildTranscript? = synchronized(children) {
        children[childSessionId]
    }

    /** Creates the child thread on first use; never triggers a fetch. */
    fun ensure(childSessionId: String, ownerThreadId: String?): ChildTranscript = synchronized(children) {
        children.getOrPut(childSessionId) {
            ChildTranscript(ConversationThread(childSessionId, parentThreadId = ownerThreadId))
        }
    }

    /**
     * Projects a fetch result into the child thread and folds the terminal
     * outcome into the parent card. The projection reuses the standard
     * [ConversationThread.restore] snapshot path, so child items render
     * through the same activity/item model as the main list.
     */
    fun applyTranscript(
        childSessionId: String,
        owner: ConversationThread?,
        result: Result<DevEcoHttpApi.TranscriptResult>,
        silent: Boolean,
    ) {
        val entry = synchronized(children) { children[childSessionId] } ?: return
        result.fold(
            onSuccess = {
                val transcriptStartedAt = it.entries
                    .filter { transcriptEntry -> transcriptEntry.role == "user" && transcriptEntry.createdAt > 0 }
                    .minOfOrNull { transcriptEntry -> transcriptEntry.createdAt }
                    ?: it.entries.filter { transcriptEntry -> transcriptEntry.createdAt > 0 }
                        .minOfOrNull { transcriptEntry -> transcriptEntry.createdAt }
                    ?: entry.startedAt
                val parentStartedAt = owner?.subagentStartedAtForChild(childSessionId) ?: 0L
                entry.startedAt = listOf(entry.startedAt, parentStartedAt, transcriptStartedAt)
                    .filter { startedAt -> startedAt > 0 }
                    .minOrNull()
                    ?: entry.startedAt
                entry.thread.restore(transcriptToChatItems(it.entries))
                entry.loading = false
                entry.error = null
                entry.messageCount = it.messageCount
                entry.truncated = it.truncated
                owner?.refineSubagentOutcome(childSessionId, entry.thread.terminalTranscriptError() != null)
            },
            onFailure = {
                entry.loading = false
                if (!silent) entry.error = it.message ?: it.javaClass.simpleName
            },
        )
    }

    /** The owner session closed: its children's threads are never reused. */
    fun releaseOwner(ownerSessionId: String) {
        synchronized(children) {
            children.entries.removeIf { it.value.thread.parentThreadId == ownerSessionId }
        }
    }

    fun clear() {
        synchronized(children) { children.clear() }
    }
}

/**
 * Maps transcript entries onto synthetic [ConversationItem]s so the child
 * thread can reuse the main list's renderers (markdown, tool rows, merged
 * tool groups, thoughts).
 */
internal fun transcriptToChatItems(entries: List<DevEcoHttpApi.TranscriptEntry>): List<ConversationItem> =
    entries.mapNotNull { entry ->
        // The dispatch prompt is model-facing instruction text, not subagent
        // activity; the pane shows what the subagent did, not what it was told.
        if (entry.kind == DevEcoHttpApi.TranscriptKind.TEXT && entry.role == "user") return@mapNotNull null
        when (entry.kind) {
            DevEcoHttpApi.TranscriptKind.TEXT -> ConversationItem.agent(
                id = entry.id,
                text = entry.text,
                createdAt = entry.createdAt,
                completedAt = entry.completedAt,
            )

            DevEcoHttpApi.TranscriptKind.REASONING ->
                ConversationItem.thought(
                    id = entry.id,
                    text = entry.text,
                    state = if (entry.completedAt > 0) {
                        AssistantContentState.Completed
                    } else {
                        AssistantContentState.Streaming
                    },
                    createdAt = entry.createdAt,
                    completedAt = entry.completedAt,
                )

            DevEcoHttpApi.TranscriptKind.TOOL -> {
                val tool = entry.tool ?: return@mapNotNull null
                val status = when (tool.status) {
                    "completed" -> ToolCallStatus.COMPLETED
                    "error" -> ToolCallStatus.FAILED
                    else -> ToolCallStatus.IN_PROGRESS
                }
                toolItemFrom(
                    SessionUpdate.ToolCall(
                        toolCallId = ToolCallId(entry.id),
                        title = tool.title?.takeIf { it.isNotBlank() } ?: tool.name,
                        status = status,
                        content = listOf(
                            ToolCallContent.Content(ContentBlock.Text(tool.output.orEmpty())),
                        ),
                        locations = emptyList(),
                        rawInput = parseJsonMapToJson(tool.input),
                        rawOutput = tool.exitCode?.let { exitCode ->
                            JsonObject(mapOf("exit" to JsonPrimitive(exitCode)))
                        },
                        _meta = JsonObject(mapOf("toolName" to JsonPrimitive(tool.name))),
                    ),
                    createdAt = entry.createdAt,
                    completedAt = entry.completedAt,
                )
            }

            DevEcoHttpApi.TranscriptKind.ERROR -> ConversationItem.system(
                id = entry.id,
                title = MyMessageBundle.message("session.tool.call"),
                text = entry.text,
                createdAt = entry.createdAt,
                completedAt = entry.completedAt,
            )
        }
    }

/** Pretty-printed tool input JSON back into the JsonElement the renderers parse. */
private fun parseJsonMapToJson(json: String?): JsonElement? = json?.takeIf { it.isNotBlank() }
    ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
