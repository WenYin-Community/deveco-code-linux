package org.deveco.code.session.ui.messages.tool

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.SmallSpinner
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.acp.ChatSessionRef
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.ui.LocalOpenChatSession
import org.deveco.code.session.ui.selection.ChatSessionTitleParts
import org.deveco.code.session.ui.selection.chatSessionTitleKey
import org.deveco.code.session.ui.selection.chatSessionTitleParts
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.session.ui.selection.selectionTextBlock
import org.deveco.code.util.clickable
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

@Composable
internal fun ChatSessionReadRow(
    item: ToolItem,
    session: ChatSessionRef,
    muted: Color,
    running: Boolean,
    failed: Boolean,
) {
    val openChatSession = LocalOpenChatSession.current
    val title = chatSessionTitle(item, session)
    val sessionStatus = chatSessionStatusLabel(session.status)
    val parts = chatSessionTitleParts(
        action = chatSessionActionLabel(running, failed),
        title = title,
        status = sessionStatus,
    )
    val titleLayout = remember { mutableStateOf<TextLayoutResult?>(null) }
    var hovered by remember { mutableStateOf(false) }

    Row(
        Modifier
            .fillMaxWidth()
            .hoverable { hovered = it }
            .background(if (hovered) muted.copy(alpha = 0.06f) else Color.Transparent)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (running) {
            SmallSpinner(modifier = Modifier.size(12.dp), size = 12.dp)
        } else {
            Icon(
                key = if (failed) AllIconsKeys.General.Warning else AllIconsKeys.General.InspectionsOK,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = chatSessionTitleAnnotatedString(parts, titleColor = DevEcoTheme.foreground),
            color = if (failed) DevEcoTheme.danger else muted,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { titleLayout.value = it },
            // A null title projects no block; action/status stay zero-width decoration.
            modifier = Modifier.weight(1f)
                .selectionTextBlock(title?.let { chatSessionTitleKey(item.id) }, titleLayout),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = MyMessageBundle.message("session.tool.readChatSession.open"),
            color = DevEcoTheme.linkAccent,
            fontSize = 12.sp,
            maxLines = 1,
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .selectionExclusion()
                .clickable { openChatSession(session.sessionID, title.orEmpty()) }
                .padding(horizontal = 4.dp, vertical = 2.dp),
        )
    }
}

internal fun chatSessionTitle(item: ToolItem, session: ChatSessionRef): String? =
    session.title?.takeIf { it.isNotBlank() }
        ?: item.native.title.takeIf {
            it.isNotBlank() && !it.equals("read_chat_session", ignoreCase = true)
        }

/**
 * Builds the logical title text equal to [ChatSessionTitleParts.rendered] with title styling, keeping
 * the full-title offsets of [chatSessionTitleTextMap] aligned (action/status are zero-width). Compose
 * end-ellipsis is layout-only clipping: the hidden title tail stays in the logical map but is not
 * pointer-reachable.
 */
internal fun chatSessionTitleAnnotatedString(parts: ChatSessionTitleParts, titleColor: Color): AnnotatedString =
    buildAnnotatedString {
        append(parts.rendered)
        if (parts.title != null && parts.titleStart >= 0 && parts.titleEnd > parts.titleStart) {
            addStyle(SpanStyle(color = titleColor), parts.titleStart, parts.titleEnd)
        }
    }

/** Shared by the renderer and the selection copy glue so painted and copied labels match. */
internal fun chatSessionActionLabel(running: Boolean, failed: Boolean): String = MyMessageBundle.message(
    when {
        running -> "session.tool.readChatSession.running"
        failed -> "session.tool.readChatSession.failed"
        else -> "session.tool.readChatSession.done"
    },
)

internal fun chatSessionStatusLabel(status: String?): String? = when (status) {
    "interrupted" -> MyMessageBundle.message("todo.turnPaused")
    "running" -> MyMessageBundle.message("session.status.running")
    "completed" -> MyMessageBundle.message("session.status.completed")
    "failed" -> MyMessageBundle.message("message.status.failed")
    else -> null
}

internal fun isListChatSessionsTool(item: ToolItem): Boolean {
    val metadata = (item.rawOutput() as? JsonObject)?.get("metadata") as? JsonObject
    return item.name() == "list_chat_sessions" ||
        item.native.title.equals("list_chat_sessions", ignoreCase = true) ||
        metadata?.containsKey("sessionIDs") == true
}

@Composable
internal fun ChatSessionListRow(
    muted: Color,
    running: Boolean,
    failed: Boolean,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (running) {
            SmallSpinner(modifier = Modifier.size(12.dp), size = 12.dp)
        } else {
            Icon(
                key = if (failed) AllIconsKeys.General.Warning else AllIconsKeys.General.InspectionsOK,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = MyMessageBundle.message(
                when {
                    running -> "session.tool.listChatSessions.running"
                    failed -> "session.tool.listChatSessions.failed"
                    else -> "session.tool.listChatSessions.done"
                },
            ),
            color = if (failed) DevEcoTheme.danger else muted,
            fontSize = 12.sp,
        )
    }
}
