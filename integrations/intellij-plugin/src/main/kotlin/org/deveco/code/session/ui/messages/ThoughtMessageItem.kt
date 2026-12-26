package org.deveco.code.session.ui.messages

import org.deveco.code.util.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.SESSION_FIND_THOUGHT_RUN
import org.deveco.code.session.model.SESSION_FIND_THOUGHT_HEADER_RUN
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.ui.drawTreeLine
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.thoughtBodyKey
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

internal val DropdownIconKey = PathIconKey("/icons/dropdown.svg", DevEcoTheme::class.java)

internal val StopIconKey = PathIconKey("/icons/stop.svg", DevEcoTheme::class.java)

internal fun ConversationItem.Assistant.Thought.headerText(text: String = this.text): String {
    val lines = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
    val content = if (state is AssistantContentState.Streaming) {
        lines.lastOrNull()
    } else {
        lines.firstOrNull()
    }
    return content ?: MyMessageBundle.message(
        if (state is AssistantContentState.Streaming) {
            "session.process.thinking.active"
        } else {
            "message.thinking"
        },
    )
}

internal fun ConversationItem.Assistant.Thought.displayHeaderText(
    expanded: Boolean,
    text: String = this.text,
): String = if (expanded) "Thinking" else headerText(text)

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun ThoughtItem(
    item: ConversationItem.Assistant.Thought,
    muted: Color,
    expandedThoughts: MutableMap<String, Boolean>,
    preserveScroll: ((() -> Unit) -> Unit),
    showHeader: Boolean = true,
    showTreeLine: Boolean = true,
    textOverride: String? = null,
) {
    val expanded = expandedThoughts[item.id] ?: false
    val displayText = textOverride ?: item.text
    Column(Modifier.fillMaxWidth()) {
        if (showHeader) {
            var hovered by remember { mutableStateOf(false) }
            val toggleExpanded = {
                preserveScroll { expandedThoughts[item.id] = !expanded }
            }
            // Header row
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                    .focusable()
                    .semantics {
                        role = Role.Button
                        contentDescription = if (expanded) "Collapse thinking" else "Expand thinking"
                    }
                    .hoverable { hovered = it }
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown &&
                            (event.key == Key.Enter || event.key == Key.Spacebar)
                        ) {
                            toggleExpanded()
                            true
                        } else {
                            false
                        }
                    }
                    .clickable(onClick = toggleExpanded),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                    if (hovered) {
                        Icon(
                            key = if (expanded) AllIconsKeys.General.ChevronDown else AllIconsKeys.General.ChevronRight,
                            contentDescription = if (expanded) "Collapse thinking" else "Expand thinking",
                            modifier = Modifier.size(12.dp),
                        )
                    } else {
                        Icon(
                            key = AllIconsKeys.Actions.IntentionBulbGrey,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    if (expanded) {
                        AnnotatedString(item.displayHeaderText(expanded, displayText))
                    } else {
                        findHighlightedText(
                            item.displayHeaderText(expanded, displayText),
                            SESSION_FIND_THOUGHT_HEADER_RUN,
                        )
                    },
                    color = DevEcoTheme.thoughtTextColor,
                    fontSize = DevEcoTheme.thoughtLabelSize.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (expanded) {
                                Modifier
                            } else {
                                Modifier.findHitReveal(SESSION_FIND_THOUGHT_HEADER_RUN)
                            },
                        ),
                )
            }
        }
        // Content - no indent here when showHeader is false (parent handles layout)
        if (expanded || !showHeader) {
            val contentModifier = Modifier
                .fillMaxWidth()
                .then(
                    if (showTreeLine) Modifier.drawTreeLine() else Modifier,
                )
            Box(contentModifier) {
                Box(Modifier.padding(start = DevEcoTheme.thoughtIndent.dp)) {
                    val thoughtTextStyle = TextStyle(
                        color = DevEcoTheme.thoughtTextColor,
                        fontSize = DevEcoTheme.thoughtLabelSize.sp,
                    )
                    val hitLayout = rememberFindHitLayout()
                    Text(
                        text = findHighlightedText(displayText, SESSION_FIND_THOUGHT_RUN),
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectionIdentityBlock(thoughtBodyKey(item.id), hitLayout, displayText)
                            .findHitReveal(SESSION_FIND_THOUGHT_RUN, hitLayout),
                        style = thoughtTextStyle,
                        softWrap = true,
                        onTextLayout = { hitLayout.value = it },
                    )
                }
            }
        }
    }
}
