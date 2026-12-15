package org.deveco.code.session.panel

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import org.deveco.code.util.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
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
private const val NEW_TAB_CONTENT_MAX_WIDTH_DP = 960
private const val NEW_TAB_CELL_TARGET_DP = 130

internal data class NewTabLayout(
    val columns: Int,
    val contentWidthDp: Int,
    val cardWidthDp: Int,
    val cardHeightDp: Int,
    val gapDp: Int,
    val outerPaddingDp: Int,
    val cardPaddingDp: Int,
    val iconSizeDp: Int,
    val urlFieldHeightDp: Int,
    val sectionTopPaddingDp: Int,
    val sectionGapDp: Int,
) {
    val compact: Boolean get() = cardHeightDp <= 60
}

/**
 * The launcher is a centered column whose tiles share the row width evenly,
 * like the reference new-tab page: the column count grows with the live panel
 * width so each cell stays near the target size, and a partial last row keeps
 * the same cell width instead of stretching.
 */
internal fun newTabLayout(widthDp: Float, heightDp: Float): NewTabLayout {
    val outerPadding = if (widthDp < 400f) 12 else 16
    val contentWidth = minOf(widthDp - outerPadding * 2f, NEW_TAB_CONTENT_MAX_WIDTH_DP.toFloat())
    val gap = 10
    val columns = (((contentWidth + gap) / (NEW_TAB_CELL_TARGET_DP + gap)).toInt()).coerceIn(1, 6)
    val cellWidth = ((contentWidth - (columns - 1) * gap) / columns).toInt()
    val shortPanel = heightDp < 420f
    return NewTabLayout(
        columns = columns,
        contentWidthDp = contentWidth.toInt(),
        cardWidthDp = cellWidth,
        cardHeightDp = if (shortPanel) 56 else 72,
        gapDp = gap,
        outerPaddingDp = outerPadding,
        cardPaddingDp = 12,
        iconSizeDp = 16,
        urlFieldHeightDp = if (shortPanel) 38 else 44,
        sectionTopPaddingDp = if (shortPanel) 14 else 20,
        sectionGapDp = 10,
    )
}

/**
 * New tab (§8): a pill-shaped URL field, then the reference's "New" section.
 * Every action is a large, quiet tile so nothing is hidden behind a menu.
 */
@Composable
internal fun NewTabView(
    onOpenView: (PanelTabType, String?) -> Unit,
    onOpenSubagent: () -> Unit,
    canOpenSideChat: Boolean = true,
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

    fun openCard(card: NewTabCardModel) {
        if (card.action == PanelTabType.SIDE_CHAT && !canOpenSideChat) return
        if (card.action == PanelTabType.SUBAGENTS) onOpenSubagent()
        else onOpenView(card.action, null)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val layout = newTabLayout(maxWidth.value, maxHeight.value)
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = layout.outerPaddingDp.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .widthIn(max = layout.contentWidthDp.dp)
                    .align(Alignment.CenterHorizontally),
            ) {
                UrlField(
                    query = query,
                    focus = focus,
                    heightDp = layout.urlFieldHeightDp,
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
                notice?.let { message ->
                    Spacer(Modifier.height(4.dp))
                    Text(message, color = DevEcoTheme.danger, fontSize = 11.sp, maxLines = 1)
                }
                Spacer(Modifier.height(layout.sectionTopPaddingDp.dp))
                Text(
                    MyMessageBundle.message("panel.newtab.section"),
                    color = DevEcoTheme.muted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.height(layout.sectionGapDp.dp))
                newTabCards().chunked(layout.columns).forEachIndexed { rowIndex, rowCards ->
                    if (rowIndex > 0) Spacer(Modifier.height(layout.gapDp.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(layout.gapDp.dp),
                    ) {
                        rowCards.forEach { card ->
                            NewTabCard(
                                card,
                                layout,
                                Modifier.weight(1f),
                                enabled = card.action != PanelTabType.SIDE_CHAT || canOpenSideChat,
                            ) {
                                openCard(card)
                            }
                        }
                        repeat(layout.columns - rowCards.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UrlField(
    query: String,
    focus: FocusRequester,
    heightDp: Int,
    onQuery: (String) -> Unit,
    onEnter: () -> Unit,
    onEscape: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(RoundedCornerShape(heightDp.dp / 2f))
            .background(DevEcoTheme.toolOutputBg)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            key = AllIconsKeys.Actions.Search,
            contentDescription = null,
            modifier = Modifier.size(17.dp),
            tint = DevEcoTheme.muted,
        )
        Spacer(Modifier.width(9.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text(
                    MyMessageBundle.message("panel.newtab.url.hint"),
                    color = DevEcoTheme.muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = TextStyle(color = DevEcoTheme.foreground, fontSize = 12.sp),
                cursorBrush = SolidColor(DevEcoTheme.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onEnter() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focus)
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

internal data class NewTabCardModel(
    val action: PanelTabType,
    val icon: NewTabIcon,
    val titleKey: String,
)

internal enum class NewTabIcon { TERMINAL, CHANGES, ARTIFACTS, SUBAGENTS, SIDE_CHAT, PROJECT_FILES }

internal fun newTabCards(): List<NewTabCardModel> = listOf(
    NewTabCardModel(
        PanelTabType.TERMINAL,
        NewTabIcon.TERMINAL,
        "panel.tab.terminal",
    ),
    NewTabCardModel(
        PanelTabType.SIDE_CHAT,
        NewTabIcon.SIDE_CHAT,
        "panel.tab.sidechat",
    ),
    NewTabCardModel(
        PanelTabType.PROJECT_FILES,
        NewTabIcon.PROJECT_FILES,
        "panel.tab.files",
    ),
    NewTabCardModel(
        PanelTabType.CHANGES,
        NewTabIcon.CHANGES,
        "panel.tab.changes",
    ),
    NewTabCardModel(
        PanelTabType.ARTIFACTS,
        NewTabIcon.ARTIFACTS,
        "panel.tab.artifacts",
    ),
    NewTabCardModel(
        PanelTabType.SUBAGENTS,
        NewTabIcon.SUBAGENTS,
        "panel.tab.subagents",
    ),
)

@Composable
private fun NewTabCard(
    card: NewTabCardModel,
    layout: NewTabLayout,
    modifier: Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    val background by animateColorAsState(
        targetValue = if (enabled && hovered) {
            DevEcoTheme.lightOverlay.copy(alpha = 0.34f)
        } else {
            DevEcoTheme.toolOutputBg
        },
        animationSpec = tween(110),
        label = "newTabCardBackground",
    )
    val contentColor = if (enabled) DevEcoTheme.foreground else DevEcoTheme.muted
    val shape = RoundedCornerShape(if (layout.compact) 8.dp else 10.dp)
    Column(
        modifier
            .height(layout.cardHeightDp.dp)
            .clip(shape)
            .background(background)
            .hoverable { if (enabled) hovered = it }
            .semantics { role = Role.Button }
            .clickable(enabled = enabled, onClick = onClick)
            .padding(layout.cardPaddingDp.dp),
    ) {
        TabTypeIcon(card.action, Modifier.size(layout.iconSizeDp.dp), contentColor)
        Spacer(Modifier.weight(1f))
        Text(
            text = MyMessageBundle.message(card.titleKey),
            color = contentColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 16.sp,
            maxLines = 1,
        )
    }
}
