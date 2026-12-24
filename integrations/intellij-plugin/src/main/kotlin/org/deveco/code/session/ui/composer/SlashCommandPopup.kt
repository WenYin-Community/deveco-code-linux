package org.deveco.code.session.ui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import org.deveco.code.DevEcoIcon
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.configuration.ModelChoice
import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.command.CommandKind
import org.deveco.code.session.model.command.slashCommandArgs
import org.deveco.code.session.model.command.slashCommandName
import org.deveco.code.util.handCursor
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Text

// Mirrors the TUI autocomplete cap (packages/tui/src/component/prompt/autocomplete.tsx).
private val SLASH_POPUP_MAX_ITEMS = 10
private val SLASH_PIN_ACTION_WIDTH = 22.dp
private val SLASH_PIN_ACTION_GAP = 6.dp
// Skill rows always reserve the pin slot; add its width here so ordinary rows
// keep their original description width and hover never reflows the list.
internal val SLASH_POPUP_WIDTH = 560.dp + SLASH_PIN_ACTION_WIDTH + SLASH_PIN_ACTION_GAP
private val SLASH_DETAIL_WIDTH = 340.dp
private val SLASH_DETAIL_GAP = 10.dp
internal val SLASH_POPUP_TOTAL_WIDTH = SLASH_POPUP_WIDTH + SLASH_DETAIL_WIDTH + SLASH_DETAIL_GAP
private val SLASH_TAB_HEIGHT = 36.dp
private val SLASH_LIST_BODY_HEIGHT = 168.dp
private val SLASH_FOOTER_HEIGHT = 34.dp
private val SLASH_ITEM_HEIGHT = 40.dp
internal val SLASH_POPUP_HEIGHT = SLASH_TAB_HEIGHT + SLASH_LIST_BODY_HEIGHT + SLASH_FOOTER_HEIGHT
private val SLASH_CARD_SHAPE = RoundedCornerShape(6.dp)
private const val PINNED_SKILLS_KEY = "deveco.code.composer.pinnedSkills"
private const val RECENT_SLASH_ITEMS_KEY = "deveco.code.composer.recentSlashItems"
internal const val RECENT_SLASH_ITEMS_LIMIT = 12
private const val RECENT_SECTION_KEY = "slash.section.recent"

internal data class SlashSection(val labelKey: String, val indices: List<Int>)

internal fun pinnedSkills(project: Project): Set<String> =
    PropertiesComponent.getInstance(project).getValue(PINNED_SKILLS_KEY)
        ?.lineSequence()
        ?.filter { it.isNotBlank() }
        ?.toSet()
        .orEmpty()

internal fun togglePinnedSkill(project: Project, skillId: String): Set<String> {
    val updated = pinnedSkills(project).toMutableSet()
    if (!updated.add(skillId)) updated.remove(skillId)
    PropertiesComponent.getInstance(project)
        .setValue(PINNED_SKILLS_KEY, updated.joinToString("\n").takeIf { it.isNotEmpty() })
    return updated
}

private fun SlashItem.recentKey(): String = when {
    tag == "Skill" -> "skill:${payload ?: displayText}"
    kind == SlashItemKind.MODEL -> "model:${payload ?: displayText}"
    tag == "MCP" -> "mcp:${payload ?: displayText}"
    else -> "command:${payload ?: displayText.removePrefix("/")}"
}

private fun SlashItem.recentLookupKeys(): Set<String> = buildSet {
    add(recentKey().lowercase())
    if (kind != SlashItemKind.MODEL) {
        val name = (payload ?: displayText.removePrefix("/")).lowercase()
        add(name)
        add("command:$name")
        add("skill:$name")
        add("mcp:$name")
    }
}

internal fun recentSlashKeys(project: Project): List<String> =
    PropertiesComponent.getInstance(project).getValue(RECENT_SLASH_ITEMS_KEY)
        ?.lineSequence()
        ?.filter { it.isNotBlank() }
        ?.toList()
        .orEmpty()

internal fun recordRecentSlashItem(project: Project, item: SlashItem): List<String> {
    val key = item.recentKey()
    val updated = (listOf(key) + recentSlashKeys(project).filterNot { it == key })
        .take(RECENT_SLASH_ITEMS_LIMIT)
    PropertiesComponent.getInstance(project)
        .setValue(RECENT_SLASH_ITEMS_KEY, updated.joinToString("\n"))
    return updated
}

internal fun recordRecentSlashCommand(project: Project, text: String): List<String> {
    val name = slashCommandName(text) ?: return recentSlashKeys(project)
    if (name.equals("models", ignoreCase = true)) return recentSlashKeys(project)
    val key = "command:${name.lowercase()}"
    val updated = (listOf(key) + recentSlashKeys(project).filterNot {
        it.substringAfter(':').equals(name, ignoreCase = true)
    }).take(RECENT_SLASH_ITEMS_LIMIT)
    PropertiesComponent.getInstance(project)
        .setValue(RECENT_SLASH_ITEMS_KEY, updated.joinToString("\n"))
    return updated
}

private fun recentSlashIndices(items: List<SlashItem>, recentKeys: List<String>): List<Int> {
    if (recentKeys.isEmpty()) return emptyList()
    val positions = buildMap {
        items.forEachIndexed { index, item ->
            item.recentLookupKeys().forEach { putIfAbsent(it, index) }
        }
    }
    return recentKeys.mapNotNull { key ->
        val normalized = key.lowercase()
        positions[normalized] ?: positions[normalized.substringAfter(':')]
    }.distinct()
}

// Recent stays visible as the first tab even when empty. Skills first, then
// commands, then models. Pinned skills lead their section.
internal fun slashSections(
    items: List<SlashItem>,
    pinnedSkills: Set<String> = emptySet(),
    recentKeys: List<String> = emptyList(),
): List<SlashSection> = listOf(
    SlashSection(
        RECENT_SECTION_KEY,
        recentSlashIndices(items, recentKeys),
    ),
    SlashSection(
        "slash.section.agents",
        items.indices.filter { items[it].kind == SlashItemKind.SERVER_COMMAND && items[it].isAgentCommand() },
    ),
    SlashSection(
        "slash.section.skills",
        items.indices
            .filter { items[it].tag == "Skill" }
            .sortedWith(compareByDescending { items[it].payload in pinnedSkills }),
    ),
    SlashSection(
        "slash.section.commands",
        items.indices.filter {
            items[it].tag != "Skill" &&
                !items[it].isAgentCommand() &&
                (items[it].kind == SlashItemKind.COMMAND || items[it].kind == SlashItemKind.SERVER_COMMAND)
        },
    ),
    SlashSection(
        "slash.section.models",
        items.indices.filter { items[it].kind == SlashItemKind.MODEL },
    ),
).filter { it.labelKey == RECENT_SECTION_KEY || it.indices.isNotEmpty() }

// --- Slash command popup ---

// Client-side commands: session ops executed immediately on selection; prompt-style
// server commands insert into the composer instead (see selectSlashItem).
// Carries its description keys so iterating it can never miss a localization.
private val CLIENT_COMMANDS = mapOf(
    "compact" to "slash.command.compact.desc",
    "new" to "slash.command.new.desc",
)

// Server-side commands come from the server list (the single source of truth for
// what can actually execute); KNOWN_COMMANDS only localizes the description of
// names we ship bundle keys for, so a stale entry here can never offer a dead command.
private val KNOWN_COMMANDS = CLIENT_COMMANDS + mapOf(
    "debug" to "slash.command.debug.desc",
    "explore" to "slash.command.explore.desc",
    "general" to "slash.command.general.desc",
    "goal" to "slash.command.goal.desc",
    "init" to "slash.command.init.desc",
    "review" to "slash.command.review.desc",
    "analyze" to "slash.command.analyze.desc",
    "customize-deveco" to "slash.command.customize-deveco.desc",
    "deveco-cli" to "slash.command.deveco-cli.desc",
    "hmos-dfx-analyzer" to "slash.command.hmos-dfx-analyzer.desc",
    "hmos-arkui-develop-skill" to "slash.command.hmos-arkui-develop-skill.desc",
    "hmos-design-to-arkts" to "slash.command.hmos-design-to-arkts.desc",
    "ui-verification-with-deeplink" to "slash.command.ui-verification-with-deeplink.desc",
)

internal val AGENT_COMMANDS = setOf("explore", "general")

internal enum class SlashItemKind { COMMAND, MODEL, SERVER_COMMAND }

internal data class SlashItem(
    val displayText: String,
    val description: String,
    val kind: SlashItemKind,
    val payload: String? = null,
    val tag: String? = null,
    val source: String? = null,
)

internal data class ComposerSlashCommand(
    val name: String,
    val label: String,
    val icon: String,
)

internal fun SlashItem.isAgentCommand(): Boolean =
    (payload ?: displayText.removePrefix("/")).lowercase() in AGENT_COMMANDS

/**
 * A selected agent command with no task text. The TUI inserts `/explore ` and
 * waits for the user to type the prompt before sending; dispatching the bare
 * command would create an empty subtask.
 */
internal fun isBareAgentCommand(text: String): Boolean =
    slashCommandName(text)?.lowercase() in AGENT_COMMANDS && slashCommandArgs(text).isBlank()

internal fun SlashItem.toComposerSlashCommand(): ComposerSlashCommand? {
    if (kind != SlashItemKind.SERVER_COMMAND) return null
    val commandName = payload ?: displayText.removePrefix("/")
    return ComposerSlashCommand(
        name = commandName,
        label = displayText.removePrefix("/"),
        icon = when {
            tag == "Skill" -> "skill"
            isAgentCommand() -> "panel-subagent"
            else -> "command"
        },
    )
}

internal fun computeSlashItems(
    text: String,
    models: List<ModelChoice>,
    commands: List<CommandChoice>,
): List<SlashItem> {
    val trimmed = text.trimStart()
    if (!trimmed.startsWith("/")) return emptyList()

    val afterSlash = trimmed.substring(1)
    val spaceIndex = afterSlash.indexOf(' ')
    if (spaceIndex < 0) return buildFilterItems(afterSlash.lowercase(), commands)

    val commandName = afterSlash.substring(0, spaceIndex).lowercase()
    val rest = afterSlash.substring(spaceIndex + 1)
    // A trailing space (left by command insertion or a restored draft) is not an
    // argument: keep offering command completions until real argument text appears.
    // "/models " is the exception — its trailing space opens the model sub-list.
    if (rest.isBlank() && commandName != "models") {
        return buildFilterItems(commandName, commands)
    }
    return buildSubItems(commandName, rest.trim().lowercase(), models)
}

// Matching mirrors the TUI autocomplete (packages/tui/src/component/prompt/autocomplete.tsx):
// options match on name and description, prefix hits outrank infix and description-only
// hits (the TUI doubles the fuzzysort score of prefix hits), and the list is capped.
private fun buildFilterItems(filter: String, commands: List<CommandChoice>): List<SlashItem> {
    val clientCommands = CLIENT_COMMANDS.entries.map { entry ->
        SlashItem(
            displayText = "/${entry.key}",
            description = MyMessageBundle.message(entry.value),
            kind = SlashItemKind.COMMAND,
            payload = entry.key,
            source = "builtin",
        )
    }
    val serverCommands = commands
        .filter { it.name.lowercase() !in CLIENT_COMMANDS }
        .sortedBy { it.kind.ordinal }
        .map { cmd ->
            SlashItem(
                displayText = "/${cmd.name}",
                description = KNOWN_COMMANDS[cmd.name.lowercase()]
                    ?.let { MyMessageBundle.message(it) }
                    ?: cmd.description,
                kind = SlashItemKind.SERVER_COMMAND,
                payload = cmd.name,
                tag = when (cmd.kind) {
                    CommandKind.SKILL -> "Skill"
                    CommandKind.MCP -> "MCP"
                    else -> null
                },
                source = cmd.source ?: when (cmd.kind) {
                    CommandKind.SKILL -> "skill"
                    CommandKind.MCP -> "mcp"
                    CommandKind.COMMAND -> "builtin"
                },
            )
        }
    val candidates = clientCommands + serverCommands
    if (filter.isEmpty()) return candidates
    // sortedBy is stable, so every tier keeps the client-before-server and
    // kind ordering the lists above established.
    return candidates
        .mapNotNull { item -> slashMatchRank(item, filter)?.let { it to item } }
        .sortedBy { it.first }
        .map { it.second }
        .take(SLASH_POPUP_MAX_ITEMS)
}

private fun slashMatchRank(item: SlashItem, filter: String): Int? {
    val name = item.displayText.removePrefix("/").lowercase()
    if (name.startsWith(filter)) return 0
    if (name.contains(filter)) return 1
    // Single-character queries skip descriptions: prose matches on one letter
    // ("c" in "Close this conversation...") are noise, not intent.
    if (filter.length > 1 && item.description.lowercase().contains(filter)) return 2
    return null
}

private fun buildSubItems(
    commandName: String,
    filter: String,
    models: List<ModelChoice>,
): List<SlashItem> = when (commandName) {
    "models" -> models
        .filter { matchesFilter(it.name, it.id, filter) }
        .map {
            SlashItem(
                displayText = it.name,
                description = MyMessageBundle.message("slash.command.model"),
                kind = SlashItemKind.MODEL,
                payload = it.id,
                source = "model",
            )
        }
    else -> emptyList()
}

private fun matchesFilter(name: String, id: String, filter: String): Boolean =
    filter.isEmpty() || name.lowercase().contains(filter) || id.lowercase().contains(filter)


@Composable
internal fun SlashCommandPopupContent(
    items: List<SlashItem>,
    pinnedSkills: Set<String>,
    recentKeys: List<String>,
    activeSectionLabel: String?,
    selectedIndex: Int,
    background: Color,
    muted: Color,
    accent: Color,
    onSelect: (SlashItem) -> Unit,
    onTogglePin: (SlashItem) -> Unit,
    onSectionChange: (SlashSection) -> Unit,
    onHoverIndexChange: (Int) -> Unit,
) {
    var hoveredItem by remember { mutableStateOf<SlashItem?>(null) }
    // Keep the detail pane populated before the pointer enters the list.
    val detailItem = hoveredItem ?: items.getOrNull(selectedIndex)
    val maxWidth = LocalComposerPopupMaxWidth.current
    val showDetail = maxWidth == Dp.Unspecified || maxWidth >= SLASH_POPUP_TOTAL_WIDTH
    val rowWidth = when {
        showDetail -> SLASH_POPUP_TOTAL_WIDTH
        maxWidth == Dp.Unspecified -> SLASH_POPUP_WIDTH
        else -> minOf(SLASH_POPUP_WIDTH, maxWidth)
    }
    Row(
        Modifier
            .width(rowWidth)
            .height(SLASH_POPUP_HEIGHT),
    ) {
        SlashListCard(
            items = items,
            pinnedSkills = pinnedSkills,
            recentKeys = recentKeys,
            activeSectionLabel = activeSectionLabel,
            selectedIndex = selectedIndex,
            background = background,
            muted = muted,
            accent = accent,
            onSelect = onSelect,
            onTogglePin = onTogglePin,
            onSectionChange = onSectionChange,
            onHoverItem = { hoveredItem = it },
            onHoverIndex = onHoverIndexChange,
        )
        if (showDetail) {
            Spacer(Modifier.width(SLASH_DETAIL_GAP))
            SlashDetailCard(detailItem, background, muted)
        }
    }
}

@Composable
private fun SlashListCard(
    items: List<SlashItem>,
    pinnedSkills: Set<String>,
    recentKeys: List<String>,
    activeSectionLabel: String?,
    selectedIndex: Int,
    background: Color,
    muted: Color,
    accent: Color,
    onSelect: (SlashItem) -> Unit,
    onTogglePin: (SlashItem) -> Unit,
    onSectionChange: (SlashSection) -> Unit,
    onHoverItem: (SlashItem?) -> Unit,
    onHoverIndex: (Int) -> Unit,
) {
    val sections = remember(items, pinnedSkills, recentKeys) {
        slashSections(items, pinnedSkills, recentKeys)
    }
    val activeSection = sections.firstOrNull { it.labelKey == activeSectionLabel } ?: sections.firstOrNull()
    val scrollState = rememberScrollState()
    val selectedBg = accent.copy(alpha = 0.12f)
    val itemHeightPx = with(LocalDensity.current) { SLASH_ITEM_HEIGHT.toPx().toInt() }
    val listPaddingPx = with(LocalDensity.current) { 4.dp.roundToPx() }

    LaunchedEffect(activeSection, selectedIndex) {
        val position = activeSection?.indices?.indexOf(selectedIndex) ?: -1
        if (position < 0) return@LaunchedEffect
        val targetTop = listPaddingPx + position * itemHeightPx
        val targetBottom = targetTop + itemHeightPx
        val viewportTop = scrollState.value
        val viewportBottom = viewportTop + scrollState.viewportSize
        if (targetTop < viewportTop) {
            scrollState.animateScrollTo(targetTop)
        } else if (targetBottom > viewportBottom) {
            scrollState.animateScrollTo((targetBottom - scrollState.viewportSize).coerceAtLeast(0))
        }
    }

    val maxWidth = LocalComposerPopupMaxWidth.current
    val listWidth = if (maxWidth == Dp.Unspecified) SLASH_POPUP_WIDTH else minOf(SLASH_POPUP_WIDTH, maxWidth)
    Column(
        Modifier
            .width(listWidth)
            .height(SLASH_POPUP_HEIGHT)
            .clip(SLASH_CARD_SHAPE)
            .background(background)
            .border(1.dp, DevEcoTheme.popupBorder, SLASH_CARD_SHAPE),
    ) {
        SlashSectionTabs(
            sections = sections,
            active = activeSection,
            muted = muted,
            accent = accent,
            onSectionChange = onSectionChange,
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(SLASH_LIST_BODY_HEIGHT),
        ) {
            if (activeSection == null) {
                Text(
                    MyMessageBundle.message("composer.slash.empty"),
                    color = muted,
                    fontSize = 13.sp,
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                )
            } else if (activeSection.indices.isEmpty()) {
                Text(
                    MyMessageBundle.message("composer.slash.empty.recent"),
                    color = muted,
                    fontSize = 13.sp,
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                )
            } else {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(vertical = 4.dp),
                ) {
                    activeSection.indices.forEach { index ->
                        val item = items[index]
                        SlashItemRow(
                            item = item,
                            pinned = item.payload in pinnedSkills,
                            selected = index == selectedIndex,
                            selectedBg = selectedBg,
                            muted = muted,
                            accent = accent,
                            onClick = { onSelect(item) },
                            onTogglePin = if (item.tag == "Skill" && activeSection.labelKey != RECENT_SECTION_KEY) {
                                { onTogglePin(item) }
                            } else {
                                null
                            },
                            onHoverChanged = { hovered ->
                                onHoverItem(if (hovered) item else null)
                                if (hovered) onHoverIndex(index)
                            },
                        )
                    }
                }
                if (scrollState.maxValue > 0) {
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(scrollState),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight()
                            .padding(end = 2.dp),
                        style = ScrollbarStyle(
                            minimalHeight = 16.dp,
                            thickness = 6.dp,
                            shape = RoundedCornerShape(3.dp),
                            hoverDurationMillis = 300,
                            unhoverColor = muted.copy(alpha = 0.35f),
                            hoverColor = muted.copy(alpha = 0.65f),
                        ),
                    )
                }
            }
        }
        SlashFooter()
    }
}

@Composable
private fun SlashDetailCard(item: SlashItem?, background: Color, muted: Color) {
    if (item == null) {
        Spacer(Modifier.width(SLASH_DETAIL_WIDTH))
        return
    }
    Column(
        Modifier
            .width(SLASH_DETAIL_WIDTH)
            .clip(SLASH_CARD_SHAPE)
            .background(background)
            .border(1.dp, DevEcoTheme.popupBorder, SLASH_CARD_SHAPE)
            .padding(14.dp),
    ) {
        SlashItemDetailContent(item, muted)
    }
}

@Composable
private fun SlashItemDetailContent(item: SlashItem, muted: Color) {
    Column {
        Text(
            item.displayText.removePrefix("/"),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (item.description.isNotBlank()) {
            Spacer(Modifier.height(5.dp))
            Text(
                item.description,
                color = muted,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            MyMessageBundle.message("composer.slash.tooltip.source", slashSourceLabel(item)),
            color = muted,
            fontSize = 11.sp,
            maxLines = 1,
        )
    }
}

private fun slashSourceLabel(item: SlashItem): String {
    val key = when (item.source?.lowercase()) {
        "builtin" -> "composer.slash.source.builtin"
        "project" -> "composer.slash.source.project"
        "global" -> "composer.slash.source.global"
        "mcp" -> "composer.slash.source.mcp"
        "model" -> "composer.slash.source.model"
        "skill" -> "composer.slash.source.skill"
        else -> when {
            item.kind == SlashItemKind.MODEL -> "composer.slash.source.model"
            item.tag == "MCP" -> "composer.slash.source.mcp"
            item.tag == "Skill" -> "composer.slash.source.skill"
            else -> "composer.slash.source.builtin"
        }
    }
    return MyMessageBundle.message(key)
}

@Composable
private fun SlashSectionTabs(
    sections: List<SlashSection>,
    active: SlashSection?,
    muted: Color,
    accent: Color,
    onSectionChange: (SlashSection) -> Unit,
) {
    ComposerPopupTabs(
        labels = sections.map { MyMessageBundle.message(it.labelKey) },
        selectedIndex = sections.indexOf(active),
        height = SLASH_TAB_HEIGHT,
        muted = muted,
        accent = accent,
        onSelect = { onSectionChange(sections[it]) },
    )
}

@Composable
private fun SlashItemRow(
    item: SlashItem,
    pinned: Boolean,
    selected: Boolean,
    selectedBg: Color,
    muted: Color,
    accent: Color,
    onClick: () -> Unit,
    onTogglePin: (() -> Unit)?,
    onHoverChanged: (Boolean) -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    val title = item.displayText.removePrefix("/")
    Row(
        Modifier
            .fillMaxWidth()
            .height(SLASH_ITEM_HEIGHT)
            .hoverable {
                hovered = it
                onHoverChanged(it)
            }
            .clickable(onClick = onClick)
            .handCursor()
            .background(if (selected) selectedBg else Color.Transparent)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DevEcoIcon(
            name = when {
                item.tag == "Skill" -> "skill"
                item.kind == SlashItemKind.MODEL -> "model"
                item.isAgentCommand() -> "panel-subagent"
                else -> "command"
            },
            modifier = Modifier.size(16.dp),
            tint = DevEcoTheme.controlIcon,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            title,
            color = Color.Unspecified,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(10.dp))
        Text(
            item.description,
            color = muted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onTogglePin != null) {
            Spacer(Modifier.width(SLASH_PIN_ACTION_GAP))
            if (hovered || selected || pinned) {
                SlashPinButton(pinned, accent, muted, onTogglePin)
            } else {
                Spacer(Modifier.size(SLASH_PIN_ACTION_WIDTH))
            }
        }
        item.tag?.takeIf { it != "Skill" }?.let { tag ->
            Spacer(Modifier.width(8.dp))
            Text(
                tag,
                color = accent.copy(alpha = 0.6f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SlashFooter() {
    val hintColor = DevEcoTheme.controlIcon
    Row(
        Modifier
            .fillMaxWidth()
            .height(SLASH_FOOTER_HEIGHT)
            .background(DevEcoTheme.subtleOverlay.copy(alpha = 0.32f))
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SlashFooterHint(listOf("↑↓"), MyMessageBundle.message("composer.slash.footer.select"), hintColor)
            SlashFooterHint(listOf("←→"), MyMessageBundle.message("composer.slash.footer.switch"), hintColor)
            SlashFooterHint(
                listOf("Enter", "Tab"),
                MyMessageBundle.message("composer.slash.footer.add"),
                hintColor,
            )
        }
        Spacer(Modifier.width(10.dp))
        SlashFooterHint(listOf("Esc"), MyMessageBundle.message("composer.slash.footer.close"), hintColor)
    }
}

@Composable
private fun SlashFooterHint(keys: List<String>, label: String, muted: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        keys.forEachIndexed { index, key ->
            if (index > 0) {
                Text(" / ", color = muted, fontSize = 10.sp)
            }
            Text(
                key,
                color = muted,
                fontSize = 10.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(DevEcoTheme.subtleOverlay.copy(alpha = 0.75f))
                    .border(1.dp, DevEcoTheme.popupBorder.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        Spacer(Modifier.width(5.dp))
        Text(label, color = muted, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
private fun SlashPinButton(
    pinned: Boolean,
    accent: Color,
    muted: Color,
    onTogglePin: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    val label = MyMessageBundle.message(if (pinned) "composer.slash.unpin" else "composer.slash.pin")
    Box(
        Modifier
            .size(SLASH_PIN_ACTION_WIDTH)
            .clip(RoundedCornerShape(4.dp))
            .hoverable { hovered = it }
            .clickable(onClick = onTogglePin)
            .handCursor()
            .background(if (hovered) DevEcoTheme.subtleOverlay.copy(alpha = 0.6f) else Color.Transparent),
        contentAlignment = Alignment.Center,
    ) {
        DevEcoIcon(
            name = "pin",
            contentDescription = label,
            tint = if (pinned) accent else muted.copy(alpha = 0.75f),
            modifier = Modifier.size(14.dp),
        )
    }
}
