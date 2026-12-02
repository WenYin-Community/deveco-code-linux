package org.deveco.code.session.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private const val URL_INPUT_MAX_LENGTH = 2048

/**
 * New tab (§8): URL entry above the six creation cards. Project files live in
 * the Files tab, so this field only navigates the in-panel browser (§8.1).
 */
@Composable
internal fun NewTabView(
    onOpenView: (PanelTabType, String?) -> Unit,
    onOpenSubagent: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    fun open() {
        val url = normalizeAddress(query)
        if (url == null) {
            notice = if (query.isBlank()) null else MyMessageBundle.message("panel.newtab.invalid.url")
        } else {
            notice = null
            onOpenView(PanelTabType.BROWSER, url)
        }
    }

    BoxWithConstraintsCompat {
        val twoColumns = maxWidth >= 440.dp
        Column(
            Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            UrlField(
                query = query,
                focus = focus,
                onQuery = {
                    query = it.take(URL_INPUT_MAX_LENGTH)
                    notice = null
                },
                onEnter = { open() },
                onEscape = {
                    if (query.isNotEmpty()) {
                        query = ""
                        notice = null
                    }
                },
            )
            val message = notice
            if (message != null) {
                Spacer(Modifier.height(6.dp))
                Text(message, color = DevEcoTheme.danger, fontSize = 11.sp)
            }
            Spacer(Modifier.height(10.dp))
            Text(MyMessageBundle.message("panel.newtab.section"), color = DevEcoTheme.muted, fontSize = 12.sp)
            Spacer(Modifier.height(12.dp))
            val cards = newTabCards()
            cards.chunked(if (twoColumns) 2 else 1).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { card ->
                        NewTabCard(card, Modifier.weight(1f)) { type ->
                            if (type == PanelTabType.SUBAGENTS) onOpenSubagent()
                            else onOpenView(type, null)
                        }
                    }
                    if (twoColumns && row.size == 1) Spacer(Modifier.weight(1f))
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun UrlField(
    query: String,
    focus: FocusRequester,
    onQuery: (String) -> Unit,
    onEnter: () -> Unit,
    onEscape: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(DevEcoTheme.toolOutputBg)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(AllIconsKeys.General.Web, null, Modifier.size(18.dp), tint = DevEcoTheme.muted)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(MyMessageBundle.message("panel.newtab.url.hint"), color = DevEcoTheme.muted, fontSize = 13.sp)
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQuery,
                    singleLine = true,
                    textStyle = TextStyle(color = DevEcoTheme.foreground, fontSize = 13.sp),
                    cursorBrush = SolidColor(DevEcoTheme.accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onEnter() }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus)
                        .semantics { contentDescription = MyMessageBundle.message("panel.newtab.url.hint") }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.Enter, Key.NumPadEnter -> onEnter()
                                Key.Escape -> onEscape()
                                else -> return@onPreviewKeyEvent false
                            }
                            true
                        },
                )
            }
        }
    }
}

internal data class NewTabCardModel(val action: PanelTabType?, val icon: NewTabIcon, val titleKey: String)
internal enum class NewTabIcon { TERMINAL, CHANGES, SUBAGENTS, SIDE_CHAT, PROJECT_FILES, ARTIFACTS }

internal fun newTabCards(): List<NewTabCardModel> = listOf(
    NewTabCardModel(PanelTabType.TERMINAL, NewTabIcon.TERMINAL, "panel.tab.terminal"),
    NewTabCardModel(PanelTabType.CHANGES, NewTabIcon.CHANGES, "panel.tab.changes"),
    NewTabCardModel(PanelTabType.SUBAGENTS, NewTabIcon.SUBAGENTS, "panel.tab.subagents"),
    NewTabCardModel(PanelTabType.SIDE_CHAT, NewTabIcon.SIDE_CHAT, "panel.tab.sidechat"),
    NewTabCardModel(PanelTabType.PROJECT_FILES, NewTabIcon.PROJECT_FILES, "panel.tab.files"),
    NewTabCardModel(PanelTabType.ARTIFACTS, NewTabIcon.ARTIFACTS, "panel.tab.artifacts"),
)

@Composable
private fun NewTabCard(
    card: NewTabCardModel,
    modifier: Modifier,
    onOpenView: (PanelTabType) -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Column(
        modifier.clip(RoundedCornerShape(8.dp)).background(if (hovered) DevEcoTheme.hover else DevEcoTheme.toolOutputBg)
            .hoverable { hovered = it }.clickable {
                card.action?.let(onOpenView)
            }.padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
        when (card.icon) {
            NewTabIcon.TERMINAL -> TabTypeIcon(PanelTabType.TERMINAL, Modifier.size(18.dp), DevEcoTheme.foreground)
            NewTabIcon.CHANGES -> TabTypeIcon(PanelTabType.CHANGES, Modifier.size(18.dp), DevEcoTheme.foreground)
            NewTabIcon.SUBAGENTS -> TabTypeIcon(PanelTabType.SUBAGENTS, Modifier.size(18.dp), DevEcoTheme.foreground)
            NewTabIcon.SIDE_CHAT -> TabTypeIcon(PanelTabType.SIDE_CHAT, Modifier.size(18.dp), DevEcoTheme.foreground)
            NewTabIcon.PROJECT_FILES -> TabTypeIcon(PanelTabType.PROJECT_FILES, Modifier.size(18.dp), DevEcoTheme.foreground)
            NewTabIcon.ARTIFACTS -> TabTypeIcon(PanelTabType.ARTIFACTS, Modifier.size(18.dp), DevEcoTheme.foreground)
        }
        Spacer(Modifier.height(18.dp))
        Text(MyMessageBundle.message(card.titleKey), color = DevEcoTheme.foreground, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun BoxWithConstraintsCompat(content: @Composable androidx.compose.foundation.layout.BoxWithConstraintsScope.() -> Unit) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize(), content = content)
}
