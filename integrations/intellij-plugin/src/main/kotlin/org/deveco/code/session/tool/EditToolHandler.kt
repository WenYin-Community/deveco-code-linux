package org.deveco.code.session.tool

import com.agentclientprotocol.model.ToolCallStatus
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.util.messages.MessageBus
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.ledger.ChangeCardLog
import org.deveco.code.session.ledger.FileChangeLedger
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.TOOL_BUS_TOPIC
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.deveco.code.session.model.conversation.ToolBusListener
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.content
import org.deveco.code.session.model.conversation.isFileEdit
import org.deveco.code.session.model.conversation.locations
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.model.conversation.toolItemFrom
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Owns all edit/write/delete side effects for one session: permission-time snapshots, live
 * capture, terminal resolution, and VFS refresh. FileMutation is the single mutable edit
 * projection; this module updates that instance directly.
 */
internal class EditToolHandler(
    private val messageBus: MessageBus,
    private val currentSessionId: () -> String,
    private val refreshFiles: (List<String>) -> Unit,
    workingDirectory: String,
    private val disposable: Disposable,
    private val editTracker: ToolEditTracker = ToolEditTracker(currentSessionId(), workingDirectory),
    private val onFileEdits: (String, List<ToolEditTracker.FileEdit>) -> Unit = { _, _ -> },
    private val fileLedger: FileChangeLedger? = null,
    private val turnIdForItem: (String) -> String? = { null },
    private val eventExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DevEco edit tools ${currentSessionId()}").apply { isDaemon = true }
    },
) {
    private val log = Logger.getInstance(EditToolHandler::class.java)

    @Volatile
    private var disposed = false

    init {
        messageBus.connect(disposable).subscribe(
            TOOL_BUS_TOPIC,
            ToolBusListener(::schedule),
        )
        Disposer.register(disposable) {
            disposed = true
            (eventExecutor as? ExecutorService)?.shutdownNow()
        }
    }

    private fun schedule(event: ToolBusEvent) {
        if (event.sessionId != currentSessionId() || disposed) return
        if (event is ToolBusEvent.PermissionRequested) {
            // The permission handler may auto-approve immediately after this callback.
            handleSafely(event)
            return
        }
        try {
            eventExecutor.execute { handleSafely(event) }
        } catch (_: RejectedExecutionException) {
            // The module was disposed between publication and submission.
        }
    }

    private fun handleSafely(event: ToolBusEvent) {
        try {
            when (event) {
                is ToolBusEvent.Updated -> handleUpdate(event)

                is ToolBusEvent.PermissionRequested ->
                    capturePermissionEdit(event, editTracker, fileLedger, turnIdForItem)

                else -> Unit
            }
        } catch (e: Exception) {
            log.warn("Edit tool module failed", e)
        }
    }

    private fun handleUpdate(event: ToolBusEvent.Updated) {
        if (event.after is ConversationItem.Assistant.ToolItem.Shell) {
            if (!event.replay) {
                recordTerminalShellCapture(
                    event,
                    event.after,
                    fileLedger,
                    turnIdForItem,
                    refreshFiles = refreshFiles,
                )
            }
            return
        }
        val after = event.after as? ConversationItem.Assistant.ToolItem.FileMutation ?: return
        val parsed = editTracker.parseEdits(after)
        val eventTurnId = event.turnId
        val turnId = eventTurnId ?: turnIdForItem(after.id)
        if (ChangeCardLog.enabled()) {
            log.info(
                "[change-card] tool-handler session=${currentSessionId()} replay=${event.replay} " +
                    "call=${after.callId()} status=${after.status()} parsed=${parsed.size} " +
                    "eventTurn=$eventTurnId turn=$turnId source=${after.name().orEmpty()} " +
                    "basis=${if (eventTurnId == null) "fallback" else "event"}",
            )
        }
        if (!turnId.isNullOrBlank()) fileLedger?.bindTurn(after.callId(), turnId)
        when {
            after.status() == ToolCallStatus.FAILED -> {
                if (parsed.isEmpty()) {
                    if (!event.replay) completeLedger(after, turnId)
                    editTracker.discard(after)
                    return
                }
                if (!event.replay) completeLedger(after, turnId)
                // A failure can happen before or after the write. Resolve the
                // pending snapshot so the card can prove whether the file moved
                // instead of treating every failed edit as an unknown write.
                val resolved = editTracker.resolve(after, parsed)
                applyOnEdt(after, resolved)
            }

            after.status() == ToolCallStatus.COMPLETED && parsed.isNotEmpty() -> {
                if (!event.replay) completeLedger(after, turnId)
                val resolved = editTracker.resolve(after, parsed)
                applyOnEdt(after, resolved, refresh = !event.replay)
            }

            after.status() in setOf(null, ToolCallStatus.PENDING, ToolCallStatus.IN_PROGRESS) &&
                after.isFileEdit() &&
                parsed.isNotEmpty() -> {
                if (!event.replay) {
                    fileLedger?.beginToolCall(
                        callId = after.callId(),
                        turnId = turnId,
                        adapter = after.name().orEmpty(),
                        edits = parsed,
                    )
                }
                editTracker.capture(after, parsed)
                applyOnEdt(after, parsed)
            }

            after.status() == ToolCallStatus.COMPLETED &&
                after.isFileEdit() &&
                !event.replay -> {
                completeLedger(after, turnId)
                applyOnEdt(after, refresh = true)
            }
        }
    }

    private fun completeLedger(
        tool: ConversationItem.Assistant.ToolItem.FileMutation,
        turnId: String?,
    ) {
        fileLedger?.completeToolCall(
            callId = tool.callId(),
            turnId = turnId,
        )
    }

    private fun applyOnEdt(
        after: ConversationItem.Assistant.ToolItem.FileMutation,
        edits: List<ToolEditTracker.FileEdit>? = null,
        refresh: Boolean = false,
    ) {
        ApplicationManager.getApplication().invokeLater {
            if (disposed) return@invokeLater
            try {
                edits?.let { onFileEdits(after.id, it) }
                if (refresh) refresh(after, edits.orEmpty())
            } catch (e: Exception) {
                log.warn("Edit tool UI update failed", e)
            }
        }
    }

    private fun refresh(
        after: ConversationItem.Assistant.ToolItem.FileMutation,
        edits: List<ToolEditTracker.FileEdit>,
    ) {
        val paths = edits.map { it.path } + listOfNotNull(after.locations().firstOrNull()?.path)
        refreshFiles(paths)
    }

    fun applySessionDiffs(
        diffProvider: () -> List<DevEcoHttpApi.FileEditDiff>,
        items: List<ConversationItem>,
        applyOnUi: ((() -> Unit) -> Unit),
    ) {
        val diffs = try {
            diffProvider()
        } catch (e: Exception) {
            log.warn("Failed to restore session diff for ${currentSessionId()}", e)
            return
        }
        if (diffs.isEmpty()) return
        val byPath = diffs.associateBy { it.path }
        val resolved = items.mapNotNull { item ->
            val current = item.toolCall() as? ConversationItem.Assistant.ToolItem.FileMutation ?: return@mapNotNull null
            if (current.fileEdits.isNotEmpty()) return@mapNotNull null
            val diff = byPath[current.primaryPath] ?: return@mapNotNull null
            item.id to listOf(ToolEditTracker.FileEdit(diff.path, diff.additions, diff.deletions))
        }
        if (resolved.isEmpty()) return
        applyOnUi {
            resolved.forEach { (itemId, edits) -> onFileEdits(itemId, edits) }
        }
    }
}

internal fun recordTerminalShellCapture(
    event: ToolBusEvent.Updated,
    shell: ConversationItem.Assistant.ToolItem.Shell,
    fileLedger: FileChangeLedger?,
    turnIdForItem: (String) -> String? = { null },
    refreshFiles: (List<String>) -> Unit = {},
) {
    if (event.replay || shell.status() !in setOf(ToolCallStatus.COMPLETED, ToolCallStatus.FAILED)) return
    val turnId = event.turnId ?: turnIdForItem(shell.id)
    if (!turnId.isNullOrBlank()) {
        fileLedger?.bindTurn(
            callId = shell.callId(),
            turnId = turnId,
            captureAdapter = FileChangeLedger.SHELL_CAPTURE_ADAPTER,
        )
    }
    val imported = fileLedger?.importCommittedCaptureIfPresent(shell.callId(), turnId) ?: return
    if (imported.importedPaths.isNotEmpty()) refreshFiles(imported.importedPaths)
}

internal fun capturePermissionEdit(
    event: ToolBusEvent.PermissionRequested,
    editTracker: ToolEditTracker,
    fileLedger: FileChangeLedger?,
    turnIdForItem: (String) -> String? = { null },
) {
    val tool = toolItemFrom(event.toolCall) as?
        ConversationItem.Assistant.ToolItem.FileMutation ?: return
    val parsed = editTracker.parseEdits(tool)
    val turnId = event.turnId ?: turnIdForItem(tool.id)
    if (!turnId.isNullOrBlank()) fileLedger?.bindTurn(tool.callId(), turnId)
    fileLedger?.beginToolCall(
        callId = tool.callId(),
        turnId = turnId,
        adapter = tool.name().orEmpty(),
        edits = parsed,
    )
    editTracker.captureFromPermission(tool)
}

/** Creates the project-backed VFS refresher used by [EditToolHandler]. */
internal fun editVfsRefresher(project: Project): (List<String>) -> Unit = { paths ->
    val base = project.basePath
    val dirs = paths.asSequence()
        .filter { it.isNotBlank() }
        .mapNotNull { raw ->
            runCatching {
                val path = java.nio.file.Path.of(raw.trim())
                val resolved = if (path.isAbsolute ||
                    base == null
                ) {
                    path
                } else {
                    java.nio.file.Path.of(base).resolve(path)
                }
                resolved.normalize().parent?.toFile()
            }.getOrNull()
        }
        .distinctBy { it.absolutePath }
        .mapNotNull { dir ->
            generateSequence(dir) { it.parentFile }
                .firstNotNullOfOrNull {
                    com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByIoFile(it)
                }
        }
        .distinctBy { it.path }
        .toList()
    if (dirs.isNotEmpty()) {
        com.intellij.openapi.vfs.newvfs.RefreshQueue.getInstance().refresh(true, false, null, dirs)
    }
}
