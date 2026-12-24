package org.deveco.code.session.ui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.configuration.ModelCapabilities
import org.deveco.code.session.model.configuration.ModelChoice
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.ui.messages.FileIcon
import org.deveco.code.util.handCursor
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private const val MENTION_MAX_RESULTS = 20
private const val MENTION_PICK_PATH = "mention:pick"
internal val MENTION_POPUP_WIDTH = 560.dp
private val MENTION_DETAIL_WIDTH = 340.dp
private val MENTION_DETAIL_GAP = 10.dp
internal val MENTION_POPUP_TOTAL_WIDTH = MENTION_POPUP_WIDTH + MENTION_DETAIL_WIDTH + MENTION_DETAIL_GAP
private val MENTION_TAB_HEIGHT = 36.dp
private val MENTION_ITEM_HEIGHT = 40.dp
private val MENTION_LIST_BODY_HEIGHT = 168.dp
private val MENTION_FOOTER_HEIGHT = 34.dp
internal val MENTION_POPUP_HEIGHT = MENTION_TAB_HEIGHT + MENTION_LIST_BODY_HEIGHT + MENTION_FOOTER_HEIGHT
private val MENTION_CARD_SHAPE = RoundedCornerShape(6.dp)

internal enum class MentionCategory(val labelKey: String, val emptyKey: String) {
    RECENT("composer.mention.recent", "composer.mention.empty.recent"),
    FILE("composer.mention.files", "composer.mention.empty.files"),
    TASK("composer.mention.tasks", "composer.mention.empty.tasks"),
    WEB("composer.mention.web", "composer.mention.empty.web"),
    TERMINAL("composer.mention.terminal", "composer.mention.empty.terminal"),
    SUBAGENT("composer.mention.subagents", "composer.mention.empty.subagents"),
}

internal enum class MentionKind { FILE, FOLDER, PICK, TASK, WEB, TERMINAL, SUBAGENT }

internal data class MentionItem(
    val name: String,
    val path: String,
    val relativePath: String,
    val kind: MentionKind = MentionKind.FILE,
    val contextText: String? = null,
    val detail: String? = null,
) {
    val identity: String get() = "${kind.name}:$path"
}

internal data class MentionCatalog(
    private val groups: Map<MentionCategory, List<MentionItem>> = emptyMap(),
) {
    operator fun get(category: MentionCategory): List<MentionItem> = groups[category].orEmpty()

    companion object {
        val Empty = MentionCatalog()
    }
}

internal data class MentionQuery(val text: String, val start: Int)

internal enum class MentionAttachmentAction {
    IMAGE,
    FILE_REFERENCE,
    REJECT_IMAGE,
}

internal fun mentionAttachmentAction(fileName: String, model: ModelChoice?): MentionAttachmentAction =
    when {
        !isSupportedImageFile(fileName) -> MentionAttachmentAction.FILE_REFERENCE
        ModelCapabilities.supportsImages(model) -> MentionAttachmentAction.IMAGE
        else -> MentionAttachmentAction.REJECT_IMAGE
    }

private val MENTION_EXCLUDE_DIRS = setOf(
    ".gradle", "build", ".idea", "s", ".git", "node_modules", ".cxx", "oh_modules",
    "ic", "is", ".intellijPlatform", ".dbg", ".run", "gradle", ".kotlin",
)

internal fun mentionQueryAt(text: String, cursor: Int): MentionQuery? {
    val beforeCursor = text.substring(0, minOf(cursor, text.length))
    val atIndex = beforeCursor.lastIndexOf('@')
    if (atIndex < 0) return null
    if (atIndex > 0 && !beforeCursor[atIndex - 1].isWhitespace()) return null

    val query = beforeCursor.substring(atIndex + 1)
    if (query.contains(' ')) return null
    return MentionQuery(query, atIndex)
}

internal fun buildMentionCatalog(
    query: String,
    recent: List<MentionItem>,
    files: List<MentionItem>,
    tasks: List<MentionItem> = emptyList(),
    web: List<MentionItem> = emptyList(),
    terminals: List<MentionItem> = emptyList(),
    subagents: List<MentionItem> = emptyList(),
    limit: Int = MENTION_MAX_RESULTS,
): MentionCatalog = MentionCatalog(
    mapOf(
        MentionCategory.RECENT to recent
            .filter { mentionMatches(it, query) }
            .distinctBy { it.identity }
            .take(limit),
        MentionCategory.FILE to if (query.isEmpty()) {
            files.distinctBy { it.identity }.take(limit)
        } else {
            rankMentionItems(query, files, limit)
        },
        MentionCategory.TASK to rankMentionItems(query, tasks, limit),
        MentionCategory.WEB to rankMentionItems(query, web, limit),
        MentionCategory.TERMINAL to rankMentionItems(query, terminals, limit),
        MentionCategory.SUBAGENT to rankMentionItems(query, subagents, limit),
    ),
)

internal fun mentionContextPart(item: MentionItem): PromptPart.Resource.Text? {
    val text = item.contextText?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (item.kind == MentionKind.FILE || item.kind == MentionKind.FOLDER || item.kind == MentionKind.PICK) {
        return null
    }
    return PromptPart.Resource.Text(
        uri = item.path,
        text = text,
        name = item.name,
        mimeType = "text/markdown",
    )
}

internal fun rankMentionItems(
    query: String,
    items: List<MentionItem>,
    limit: Int = MENTION_MAX_RESULTS,
): List<MentionItem> = items
    .distinctBy { it.identity }
    .sortedWith(
        compareBy<MentionItem> { mentionScore(it.name, query) }
            .thenBy { mentionScore(it.relativePath, query) }
            .thenBy { it.name.length }
            .thenBy { it.relativePath.length }
            .thenBy { it.relativePath },
    )
    .take(limit)

internal fun pickMentionItem(): MentionItem = MentionItem(
    name = MyMessageBundle.message("composer.mention.pick"),
    path = MENTION_PICK_PATH,
    relativePath = MyMessageBundle.message("composer.mention.pick.hint"),
    kind = MentionKind.PICK,
)

internal fun fileMentionDefaults(
    projectFolder: MentionItem?,
    entries: List<MentionItem>,
    limit: Int = MENTION_MAX_RESULTS,
): List<MentionItem> = buildList {
    add(pickMentionItem())
    projectFolder?.let(::add)
    addAll(entries)
}.distinctBy { it.identity }.take(limit)

internal fun searchProjectFiles(
    text: String,
    project: Project,
    limit: Int = MENTION_MAX_RESULTS,
): List<MentionItem> {
    val baseDir = project.basePath
    val root = baseDir?.let { LocalFileSystem.getInstance().findFileByPath(it) }
    if (text.isEmpty()) {
        val projectFolder = root?.let { projectFolderMentionItem(it, project.name) }
        val entries = if (root != null) projectRootEntries(root, baseDir) else emptyList()
        return fileMentionDefaults(projectFolder, entries, limit)
    }
    if (baseDir == null) return emptyList()

    val recent = recentFileMentionItems(project)
        .filter { it.name.contains(text, ignoreCase = true) }
    val folderMatches = root?.children.orEmpty()
        .asSequence()
        .filter { it.isDirectory && it.isValid && it.name.contains(text, ignoreCase = true) }
        .filter { it.name !in MENTION_EXCLUDE_DIRS }
        .mapNotNull { mentionItem(it, baseDir) }
        .take(5)
        .toList()

    if (DumbService.isDumb(project)) {
        return rankMentionItems(
            text,
            folderMatches + recent + vfsMentionItems(text, project),
            limit,
        )
    }

    val scope = GlobalSearchScope.projectScope(project)
    val matchingNames = mutableSetOf<String>()
    FilenameIndex.processAllFileNames(
        { name ->
            if (name.contains(text, ignoreCase = true)) matchingNames.add(name)
            true
        },
        scope,
        null,
    )
    val rankedNames = matchingNames
        .sortedWith(
            compareBy<String> { mentionScore(it, text) }
                .thenBy { it.length }
                .thenBy { it },
        )
        .take(limit * 4)
    val indexed = mutableListOf<MentionItem>()
    FilenameIndex.processFilesByNames(
        rankedNames.toSet(),
        false,
        scope,
        null,
    ) { file ->
        mentionItem(file, baseDir)?.let { indexed.add(it) }
        indexed.size < limit * 4
    }

    val recentPaths = recent.mapTo(mutableSetOf()) { it.path }
    return rankMentionItems(
        text,
        folderMatches + recent + indexed.filter { it.path !in recentPaths } +
            if (indexed.isEmpty()) vfsMentionItems(text, project) else emptyList(),
        limit,
    )
}

internal fun recentFileMentionItems(
    project: Project,
    limit: Int = MENTION_MAX_RESULTS,
): List<MentionItem> {
    val baseDir = project.basePath ?: return emptyList()
    return mentionItems(EditorHistoryManager.getInstance(project).fileList, baseDir)
        .distinctBy { it.path }
        .take(limit)
}

/**
 * VFS fallback for dumb mode and platform tests where the filename index has not
 * caught up with fixture files yet.
 */
internal fun computeMentionItems(text: String, cursor: Int, project: Project): List<MentionItem> {
    val query = mentionQueryAt(text, cursor)?.text ?: return emptyList()
    return vfsMentionItems(query, project)
}

private fun vfsMentionItems(query: String, project: Project): List<MentionItem> {
    val baseDir = project.basePath ?: return emptyList()
    val baseVFile = LocalFileSystem.getInstance().findFileByPath(baseDir) ?: return emptyList()

    val results = mutableListOf<MentionItem>()
    VfsUtilCore.processFilesRecursively(baseVFile) { vfile ->
        if (results.size >= MENTION_MAX_RESULTS) return@processFilesRecursively false
        if (!vfile.isDirectory) {
            val relPath = vfile.path.removePrefix(baseDir).removePrefix("/").replace("\\", "/")
            val firstSeg = relPath.substringBefore('/', "")
            if (firstSeg !in MENTION_EXCLUDE_DIRS && vfile.name.contains(query, ignoreCase = true)) {
                results.add(MentionItem(vfile.name, vfile.path, relPath))
            }
        }
        true
    }
    return results
}

private fun mentionItems(files: List<VirtualFile>, baseDir: String): List<MentionItem> =
    files.mapNotNull { mentionItem(it, baseDir) }

private fun projectFolderMentionItem(root: VirtualFile, projectName: String): MentionItem = MentionItem(
    name = projectName.ifBlank { root.name },
    path = root.path,
    relativePath = root.path,
    kind = MentionKind.FOLDER,
)

private fun projectRootEntries(root: VirtualFile, baseDir: String): List<MentionItem> =
    root.children
        .asSequence()
        .filter { it.isValid && (!it.isDirectory || it.name !in MENTION_EXCLUDE_DIRS) }
        .sortedWith(
            compareBy<VirtualFile> { if (it.isDirectory) 0 else 1 }
                .thenBy { it.name.lowercase() },
        )
        .mapNotNull { mentionItem(it, baseDir) }
        .toList()

private fun mentionItem(file: VirtualFile, baseDir: String): MentionItem? {
    if (!file.isValid) return null
    val root = baseDir.replace('\\', '/').trimEnd('/')
    val absolutePath = file.path.replace('\\', '/')
    if (!absolutePath.startsWith("$root/")) return null
    val relativePath = absolutePath.removePrefix("$root/")
    if (relativePath.split('/').any { it in MENTION_EXCLUDE_DIRS }) return null
    return MentionItem(
        name = file.name,
        path = file.path,
        relativePath = relativePath,
        kind = if (file.isDirectory) MentionKind.FOLDER else MentionKind.FILE,
    )
}

private fun mentionScore(value: String, query: String): Int {
    if (query.isEmpty()) return 0
    val stem = value.substringBeforeLast('.')
    return when {
        value.equals(query, ignoreCase = true) -> 0
        stem.equals(query, ignoreCase = true) -> 1
        value.startsWith(query, ignoreCase = true) -> 2
        stem.startsWith(query, ignoreCase = true) -> 3
        value.contains(query, ignoreCase = true) -> 4
        else -> 5
    }
}

private fun mentionMatches(item: MentionItem, query: String): Boolean =
    query.isEmpty() ||
        item.name.contains(query, ignoreCase = true) ||
        item.relativePath.contains(query, ignoreCase = true)

@Composable
internal fun MentionPopupContent(
    catalog: MentionCatalog,
    categories: List<MentionCategory>,
    category: MentionCategory,
    query: String,
    selectedIndex: Int,
    background: Color,
    muted: Color,
    accent: Color,
    onCategoryChange: (MentionCategory) -> Unit,
    onSelect: (MentionItem) -> Unit,
    onHoverIndexChange: (Int) -> Unit,
) {
    var hoveredItem by remember { mutableStateOf<MentionItem?>(null) }
    val maxWidth = LocalComposerPopupMaxWidth.current
    val showDetail = maxWidth == Dp.Unspecified || maxWidth >= MENTION_POPUP_TOTAL_WIDTH
    val rowWidth = when {
        showDetail -> MENTION_POPUP_TOTAL_WIDTH
        maxWidth == Dp.Unspecified -> MENTION_POPUP_WIDTH
        else -> minOf(MENTION_POPUP_WIDTH, maxWidth)
    }
    Row(
        Modifier
            .width(rowWidth)
            .height(MENTION_POPUP_HEIGHT),
    ) {
        MentionListCard(
            catalog = catalog,
            categories = categories,
            category = category,
            query = query,
            selectedIndex = selectedIndex,
            background = background,
            muted = muted,
            accent = accent,
            onCategoryChange = onCategoryChange,
            onSelect = onSelect,
            onHoverItem = { hoveredItem = it },
            onHoverIndex = onHoverIndexChange,
        )
        if (showDetail) {
            Spacer(Modifier.width(MENTION_DETAIL_GAP))
            MentionDetailCard(hoveredItem, background, muted)
        }
    }
}

@Composable
private fun MentionListCard(
    catalog: MentionCatalog,
    categories: List<MentionCategory>,
    category: MentionCategory,
    query: String,
    selectedIndex: Int,
    background: Color,
    muted: Color,
    accent: Color,
    onCategoryChange: (MentionCategory) -> Unit,
    onSelect: (MentionItem) -> Unit,
    onHoverItem: (MentionItem?) -> Unit,
    onHoverIndex: (Int) -> Unit,
) {
    val items = catalog[category]
    val scrollState = rememberScrollState()
    val selectedBg = accent.copy(alpha = 0.12f)
    val itemHeightPx = with(LocalDensity.current) { MENTION_ITEM_HEIGHT.toPx().toInt() }

    LaunchedEffect(category, selectedIndex, items.size) {
        if (selectedIndex !in items.indices) return@LaunchedEffect
        val targetTop = selectedIndex * itemHeightPx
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
    val listWidth = if (maxWidth == Dp.Unspecified) MENTION_POPUP_WIDTH else minOf(MENTION_POPUP_WIDTH, maxWidth)
    Column(
        Modifier
            .width(listWidth)
            .height(MENTION_TAB_HEIGHT + MENTION_LIST_BODY_HEIGHT + MENTION_FOOTER_HEIGHT)
            .clip(MENTION_CARD_SHAPE)
            .background(background)
            .border(1.dp, DevEcoTheme.popupBorder, MENTION_CARD_SHAPE),
    ) {
        MentionCategoryTabs(
            categories = categories,
            active = category,
            muted = muted,
            accent = accent,
            onCategoryChange = onCategoryChange,
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(MENTION_LIST_BODY_HEIGHT),
        ) {
            if (items.isEmpty()) {
                Text(
                    MyMessageBundle.message(category.emptyKey),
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
                    items.forEachIndexed { index, item ->
                        MentionItemRow(
                            item = item,
                            query = query,
                            selected = index == selectedIndex,
                            selectedBg = selectedBg,
                            muted = muted,
                            accent = accent,
                            onClick = { onSelect(item) },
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
        MentionFooter()
    }
}

@Composable
private fun MentionDetailCard(item: MentionItem?, background: Color, muted: Color) {
    if (item == null) {
        Spacer(Modifier.width(MENTION_DETAIL_WIDTH))
        return
    }
    Column(
        Modifier
            .width(MENTION_DETAIL_WIDTH)
            .clip(MENTION_CARD_SHAPE)
            .background(background)
            .border(1.dp, DevEcoTheme.popupBorder, MENTION_CARD_SHAPE)
            .padding(14.dp),
    ) {
        MentionItemDetailContent(item, muted)
    }
}

@Composable
private fun MentionItemDetailContent(item: MentionItem, muted: Color) {
    val description = MyMessageBundle.message(mentionTooltipDescriptionKey(item.kind))
    val footer = when (item.kind) {
        MentionKind.TASK,
        MentionKind.TERMINAL,
        -> item.detail?.takeIf { it.isNotBlank() }
        MentionKind.WEB,
        MentionKind.FILE,
        MentionKind.FOLDER,
        MentionKind.PICK,
        MentionKind.SUBAGENT,
        -> item.relativePath.takeIf { it.isNotBlank() }
    }
    val secondary = when (item.kind) {
        MentionKind.TASK -> item.relativePath.takeIf { it.isNotBlank() }
        else -> description.takeIf { it.isNotBlank() }
    }
    Column {
        Text(
            item.name,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (secondary != null) {
            Spacer(Modifier.height(5.dp))
            Text(
                secondary,
                color = muted,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (footer != null && footer != secondary) {
            Spacer(Modifier.height(7.dp))
            Text(
                footer,
                color = muted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 16.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun mentionTooltipDescriptionKey(kind: MentionKind): String =
    when (kind) {
        MentionKind.FILE -> "composer.mention.tooltip.file"
        MentionKind.FOLDER -> "composer.mention.tooltip.folder"
        MentionKind.PICK -> "composer.mention.tooltip.pick"
        MentionKind.TASK -> "composer.mention.tooltip.task"
        MentionKind.WEB -> "composer.mention.tooltip.web"
        MentionKind.TERMINAL -> "composer.mention.tooltip.terminal"
        MentionKind.SUBAGENT -> "composer.mention.tooltip.subagent"
    }

@Composable
private fun MentionCategoryTabs(
    categories: List<MentionCategory>,
    active: MentionCategory,
    muted: Color,
    accent: Color,
    onCategoryChange: (MentionCategory) -> Unit,
) {
    ComposerPopupTabs(
        labels = categories.map { MyMessageBundle.message(it.labelKey) },
        selectedIndex = categories.indexOf(active),
        height = MENTION_TAB_HEIGHT,
        muted = muted,
        accent = accent,
        onSelect = { onCategoryChange(categories[it]) },
    )
}

@Composable
private fun MentionItemRow(
    item: MentionItem,
    query: String,
    selected: Boolean,
    selectedBg: Color,
    muted: Color,
    accent: Color,
    onClick: () -> Unit,
    onHoverChanged: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(MENTION_ITEM_HEIGHT)
            .hoverable { onHoverChanged(it) }
            .clickable(onClick = onClick)
            .handCursor()
            .background(if (selected) selectedBg else Color.Transparent)
            .padding(horizontal = 12.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MentionItemIcon(item)
        Spacer(Modifier.width(9.dp))
        if (item.kind == MentionKind.TASK) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    mentionName(item.name, query, accent),
                    color = Color.Unspecified,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    item.relativePath,
                    color = muted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            return@Row
        }
        Column(Modifier.weight(1f)) {
            Text(
                mentionName(item.name, query, accent),
                color = Color.Unspecified,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                item.relativePath,
                color = muted,
                fontSize = 11.sp,
                fontFamily = when (item.kind) {
                    MentionKind.FILE,
                    MentionKind.FOLDER,
                    MentionKind.WEB,
                    MentionKind.TERMINAL,
                    -> FontFamily.Monospace
                    MentionKind.PICK,
                    MentionKind.TASK,
                    MentionKind.SUBAGENT,
                    -> null
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MentionItemIcon(item: MentionItem) {
    if (item.kind == MentionKind.FILE) {
        FileIcon(filePath = item.path, modifier = Modifier.size(16.dp))
    } else {
        MentionKindIcon(item.kind, Modifier.size(16.dp))
    }
}

@Composable
internal fun MentionKindIcon(kind: MentionKind, modifier: Modifier) {
    when (kind) {
        MentionKind.FILE -> Icon(
            key = AllIconsKeys.FileTypes.Any_type,
            contentDescription = null,
            modifier = modifier,
        )
        MentionKind.FOLDER -> Icon(
            key = AllIconsKeys.Nodes.Folder,
            contentDescription = null,
            modifier = modifier,
        )
        MentionKind.PICK -> Icon(
            key = AllIconsKeys.Actions.Attach,
            contentDescription = null,
            modifier = modifier,
        )
        MentionKind.TASK -> Icon(
            key = AllIconsKeys.General.TodoDefault,
            contentDescription = null,
            modifier = modifier,
        )
        MentionKind.WEB -> Icon(
            key = AllIconsKeys.General.Web,
            contentDescription = null,
            modifier = modifier,
        )
        MentionKind.TERMINAL -> Icon(
            key = DevEcoIcons.iconKey("panel-terminal"),
            contentDescription = null,
            modifier = modifier,
            tint = DevEcoTheme.controlIcon,
        )
        MentionKind.SUBAGENT -> Icon(
            key = DevEcoIcons.iconKey("panel-subagent"),
            contentDescription = null,
            modifier = modifier,
            tint = DevEcoTheme.controlIcon,
        )
    }
}

@Composable
private fun MentionFooter() {
    val hintColor = DevEcoTheme.controlIcon
    Row(
        Modifier
            .fillMaxWidth()
            .height(MENTION_FOOTER_HEIGHT)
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
            FooterHint(listOf("↑↓"), MyMessageBundle.message("composer.mention.footer.select"), hintColor)
            FooterHint(listOf("←→"), MyMessageBundle.message("composer.mention.footer.switch"), hintColor)
            FooterHint(
                listOf("Enter", "Tab"),
                MyMessageBundle.message("composer.mention.footer.add"),
                hintColor,
            )
        }
        Spacer(Modifier.width(10.dp))
        FooterHint(listOf("Esc"), MyMessageBundle.message("composer.mention.footer.close"), hintColor)
    }
}

@Composable
private fun FooterHint(keys: List<String>, label: String, muted: Color) {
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

private fun mentionName(name: String, query: String, accent: Color): AnnotatedString {
    if (query.isEmpty()) return AnnotatedString(name)
    val start = name.indexOf(query, ignoreCase = true)
    if (start < 0) return AnnotatedString(name)
    return buildAnnotatedString {
        append(name.substring(0, start))
        withStyle(SpanStyle(color = accent, fontWeight = FontWeight.SemiBold)) {
            append(name.substring(start, start + query.length))
        }
        append(name.substring(start + query.length))
    }
}
