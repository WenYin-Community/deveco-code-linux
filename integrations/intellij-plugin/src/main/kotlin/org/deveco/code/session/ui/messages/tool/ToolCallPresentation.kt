package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.ui.messages.FileTreeParser

internal class ToolCallPresentation(
    val itemId: String,
    val state: ToolCallState,
    val detail: String?,
    val runningLabel: (String) -> String,
    val completedLabel: String,
    val failedLabel: String,
) {
    fun withState(state: ToolCallState): ToolCallPresentation = ToolCallPresentation(
        itemId,
        state,
        detail,
        runningLabel,
        completedLabel,
        failedLabel,
    )

    fun displayText(dots: String = "..."): String {
        val status = when (state) {
            ToolCallState.RUNNING -> runningLabel(dots)
            ToolCallState.COMPLETED -> completedLabel
            ToolCallState.FAILED -> failedLabel
        }
        return listOfNotNull(status, detail?.takeIf { it.isNotBlank() }).joinToString(" ")
    }
}

internal fun ToolItem.toolCallPresentation(): ToolCallPresentation {
    val labels = baselineLabels()
    return ToolCallPresentation(
        itemId = native.toolCallId.value,
        state = toolCallState(),
        detail = baselineDetail(),
        runningLabel = labels.running,
        completedLabel = labels.completed,
        failedLabel = labels.failed,
    )
}

internal fun ToolItem.toolCallTitle(): String = toolCallPresentation().displayText()

private data class ToolCallLabels(
    val running: (String) -> String,
    val completed: String,
    val failed: String,
)

private fun ToolItem.baselineLabels(): ToolCallLabels = when (name()?.lowercase()) {
    "bash", "shell", "pwsh", "powershell", "cmd" -> ToolCallLabels(
        running = { MyMessageBundle.message("command.running", it) },
        completed = MyMessageBundle.message("command.ran"),
        failed = MyMessageBundle.message("command.failed"),
    )

    "read" -> ToolCallLabels(
        running = { MyMessageBundle.message("read.running", it) },
        completed = if (ReadToolModel(this).paths.isEmpty()) {
            MyMessageBundle.message("tool.ran")
        } else {
            MyMessageBundle.message("read.ran")
        },
        failed = MyMessageBundle.message("read.failed"),
    )

    "grep" -> ToolCallLabels(
        running = { MyMessageBundle.message("search.content.running", it) },
        completed = MyMessageBundle.message("search.content.ran"),
        failed = MyMessageBundle.message("search.content.failed"),
    )

    "glob" -> ToolCallLabels(
        running = { MyMessageBundle.message("search.files.running", it) },
        completed = MyMessageBundle.message("search.files.ran"),
        failed = MyMessageBundle.message("search.files.failed"),
    )

    "task" -> ToolCallLabels(
        running = { MyMessageBundle.message("subagent.running", it) },
        completed = MyMessageBundle.message("subagent.completed"),
        failed = MyMessageBundle.message("subagent.failed"),
    )

    "webfetch" -> ToolCallLabels(
        running = { MyMessageBundle.message("fetch.running", it) },
        completed = MyMessageBundle.message("fetch.ran"),
        failed = MyMessageBundle.message("fetch.failed"),
    )

    "switch_cwd" -> ToolCallLabels(
        running = { MyMessageBundle.message("switchcwd.running", it) },
        completed = MyMessageBundle.message("switchcwd.ran"),
        failed = MyMessageBundle.message("switchcwd.failed"),
    )

    "write" -> ToolCallLabels(
        running = { MyMessageBundle.message("write.running", it) },
        completed = MyMessageBundle.message("write.ran"),
        failed = MyMessageBundle.message("write.failed"),
    )

    "edit", "apply_patch", "patch", "delete", "delete_file", "remove", "move", "rename" -> ToolCallLabels(
        running = { MyMessageBundle.message("edit.running", it) },
        completed = MyMessageBundle.message("edit.ran"),
        failed = MyMessageBundle.message("edit.failed"),
    )

    else -> ToolCallLabels(
        running = { MyMessageBundle.message("tool.running", it) },
        completed = MyMessageBundle.message("tool.ran"),
        failed = MyMessageBundle.message("tool.failed"),
    )
}

private fun ToolItem.baselineDetail(): String? = when (name()?.lowercase()) {
    "bash", "shell", "pwsh", "powershell", "cmd" -> BashToolModel(this).command
    "read" -> ReadToolModel(this).location?.path?.let(FileTreeParser::getFileName)
    "grep" -> GrepToolModel(this).pattern
    "glob" -> GlobToolModel(this).pattern
    "task" -> SubagentToolModel(this).description
    "webfetch" -> WebFetchToolModel(this).url
    "switch_cwd" -> SwitchCwdToolModel(this).target
    "edit", "write", "apply_patch", "patch", "delete", "delete_file", "remove", "move", "rename" -> {
        val model = EditToolModel(this)
        if (name()?.equals("write", ignoreCase = true) != true && model.rows.size > 1) {
            MyMessageBundle.message("tool.files.count", model.rows.size)
        } else {
            model.path?.let(FileTreeParser::getFileName)
        }
    }

    else -> GenericToolModel(this, name()).name
}

@Composable
internal fun ToolCallPresentationLabel(
    presentation: ToolCallPresentation,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    style: TextStyle? = null,
    includeDetail: Boolean = true,
    onOpenSubagentDetails: (() -> Unit)? = null,
) {
    ToolCallStatusLabel(
        itemId = presentation.itemId,
        state = presentation.state,
        runningLabel = presentation.runningLabel,
        completedLabel = presentation.completedLabel,
        failedLabel = presentation.failedLabel,
        detail = presentation.detail.takeIf { includeDetail },
        modifier = modifier,
        maxLines = maxLines,
        style = style,
        onOpenSubagentDetails = onOpenSubagentDetails,
    )
}
