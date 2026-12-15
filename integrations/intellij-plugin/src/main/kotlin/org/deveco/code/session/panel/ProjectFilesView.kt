package org.deveco.code.session.panel

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import org.deveco.code.util.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.ProjectViewTree
import com.intellij.ide.projectView.impl.nodes.BasePsiNode
import com.intellij.ide.projectView.impl.nodes.PsiDirectoryNode
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.ide.util.treeView.AbstractTreeStructure
import com.intellij.ide.util.treeView.NodeDescriptor
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.isFile
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiManager
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.tree.TreeVisitor
import com.intellij.util.ui.tree.TreeUtil
import com.intellij.ui.tree.AsyncTreeModel
import com.intellij.ui.tree.StructureTreeModel
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.platform.devEcoComposePanel
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.ui.TooltipContent
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Point
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

private val FILTER_EXCLUDED_DIRS = setOf("node_modules", "build", "dist", "out", ".git", ".gradle", "oh_modules")

/**
 * Files tab (§8.3): the clicked file on the left, project tree on the right.
 * Both panes stay mounted so the tree keeps its expansion and scroll position
 * while the preview changes. The split mirrors [ChangesView]: a persisted
 * fraction with the same minimum widths and a draggable 5dp divider.
 */
@Composable
internal fun ProjectFilesTab(
    project: Project,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val totalPx = with(density) { maxWidth.toPx() }
        val dividerPx = with(density) { 5.dp.toPx() }
        val minListPx = with(density) { 140.dp.toPx() }
        val previewMinPx = with(density) { 180.dp.toPx() }
        val available = (totalPx - dividerPx).coerceAtLeast(minListPx + previewMinPx)
        val listPx = (available * tabState.listFraction)
            .coerceIn(minListPx, (available - previewMinPx).coerceAtLeast(minListPx))
        val loFraction = minListPx / available
        val hiFraction = ((available - previewMinPx) / available).coerceAtLeast(loFraction)
        val previewPath = tabState.previewPath
        val treeVisible = tabState.projectTreeVisible != false
        val dividerInteraction = remember { MutableInteractionSource() }
        val dividerHovered by dividerInteraction.collectIsHoveredAsState()
        val resizeCursor = remember { PointerIcon(Cursor.getPredefinedCursor(Cursor.W_RESIZE_CURSOR)) }

        Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight().background(panelBackground)) {
                    if (previewPath == null) {
                        PanelEmptyState(
                            PanelTabType.PROJECT_FILES,
                            "panel.files.open",
                            "panel.files.open.hint",
                        )
                    } else {
                        PanelFilePreview(
                            project = project,
                            path = previewPath,
                            onBack = {
                                onTabState {
                                    it.copy(previewPath = null, previewLine = null, previewLimit = null)
                                }
                            },
                            onOpenInIde = { path -> onOpenFile(ToolFileLocation(path)) },
                            onPreviewPath = { nextPath ->
                                onTabState {
                                    it.copy(previewPath = nextPath, previewLine = null, previewLimit = null)
                                }
                            },
                            line = tabState.previewLine,
                            limit = tabState.previewLimit,
                            revision = tabState.previewNonce,
                            allowProjectFileSelection = false,
                            startInReadMode = false,
                            showMarkdownModeToggle = true,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                if (treeVisible) {
                    Box(
                        Modifier
                            .width(5.dp)
                            .fillMaxHeight()
                            .pointerHoverIcon(resizeCursor)
                            .hoverable(dividerInteraction)
                            .draggable(
                                state = rememberDraggableState { delta ->
                                    val next = (listPx - delta) / available
                                    onTabState { it.copy(listFraction = next.coerceIn(loFraction, hiFraction)) }
                                },
                                orientation = Orientation.Horizontal,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.width(1.dp).fillMaxHeight().background(
                                DevEcoTheme.lightOverlay.copy(alpha = if (dividerHovered) 1f else 0.6f),
                            ),
                        )
                    }
                }
                // Zero width hides the tree without disposing its Swing model,
                // so expansion and scroll positions survive the visibility toggle.
                ProjectFilesView(
                    project = project,
                    targetPath = tabState.projectTreeTargetPath,
                    targetNonce = tabState.projectTreeTargetNonce,
                    onToggleTree = { onTabState { it.copy(projectTreeVisible = false) } },
                    onPreview = { path ->
                        onTabState {
                            it.copy(previewPath = path, previewLine = null, previewLimit = null)
                        }
                    },
                    // Keep the zero-width tree mounted so hiding it preserves
                    // its Swing model, expansion and scroll position.
                    modifier = Modifier
                        .width(with(density) { if (treeVisible) listPx.toDp() else 0.dp })
                        .fillMaxHeight(),
                )
                if (!treeVisible) {
                    ProjectTreeToggle(treeVisible = false, onToggle = {
                        onTabState { it.copy(projectTreeVisible = true) }
                    })
                }
        }
    }
}

/**
 * Whether a project-relative path stays in the filtered tree.
 *
 * Pure so the filter can be unit-tested on its own: an empty filter keeps
 * everything, a hit keeps itself, and an ancestor of a hit stays so the hit
 * can be reached by expanding. This is the only place that decides visibility,
 * shared by [FilteredProjectStructure] — the v9 investigation showed the click
 * failure was never caused by filtering (empty filter = full tree).
 */
internal fun nodeMatchesFilter(relativePath: String, matches: Set<String>): Boolean {
    if (matches.isEmpty()) return true
    if (relativePath.isEmpty()) return true
    if (relativePath in matches) return true
    // Ancestor of a hit: keep it so the hit can be shown beneath.
    return matches.any { it.length > relativePath.length && it.startsWith("$relativePath/") }
}

/**
 * Project files (§8.3): the IDE's own `ProjectViewTree` over the project
 * root with a filter box above it. Filtering keeps every node whose own or a
 * descendant's name matches and expands those paths; the tree stays the only
 * index — no second file list is built.
 */
@Composable
internal fun ProjectFilesView(
    project: Project,
    targetPath: String? = null,
    targetNonce: Int = 0,
    onRefresh: () -> Unit = {},
    onToggleTree: () -> Unit = {},
    onPreview: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var filter by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<Set<String>>(emptySet()) }
    var active by remember { mutableStateOf("") }
    // Clicking a file hands its absolute path to the host, which decides how to
    // show it (the files tab keeps the tree on the right and previews on the
    // left). Directories are ignored: expanding them is the tree's own job.
    var refreshTick by remember { mutableStateOf(0) }
    val tree = remember(project, refreshTick) { ProjectFileTree(project, onPreview) }
    DisposableEffect(tree) {
        tree.attach()
        onDispose { tree.dispose() }
    }

    LaunchedEffect(tree, targetPath, targetNonce) {
        if (targetPath == null || targetNonce == 0) return@LaunchedEffect
        filter = ""
        hits = emptySet()
        active = ""
        tree.setFilter(emptySet())
        tree.revealDirectoryWhenReady(targetPath)
    }

    // 200ms debounce; the hit set is collected off the EDT from the VFS and
    // then handed to the structure, which reloads on its own executor.
    LaunchedEffect(filter, refreshTick) {
        val trimmed = filter.trim()
        if (trimmed.isEmpty()) {
            hits = emptySet()
            active = ""
            tree.setFilter(emptySet())
            return@LaunchedEffect
        }
        // Refresh rebuilt the tree; put the current filter back immediately,
        // then rescan so additions/removals are reflected.
        if (active == trimmed) tree.setFilter(hits)
        delay(200)
        val found = withContext(Dispatchers.IO) { tree.collectMatches(trimmed) }
        hits = found
        active = trimmed
        tree.setFilter(found)
    }

    Column(modifier.fillMaxWidth().background(panelBackground)) {
        FilterField(
            value = filter,
            onValue = { filter = it },
            onRefresh = {
                refreshTick++
                onRefresh()
            },
            onToggleTree = onToggleTree,
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            key(tree) {
                SwingPanel(
                    modifier = Modifier.fillMaxSize(),
                    background = panelBackground,
                    factory = { tree.host },
                )
            }
            if (active.isNotEmpty() && hits.isEmpty()) {
                Box(Modifier.fillMaxSize().background(panelBackground)) {
                    Text(
                        MyMessageBundle.message("panel.newtab.no.results"),
                        color = DevEcoTheme.muted,
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun FilterField(value: String, onValue: (String) -> Unit, onRefresh: () -> Unit, onToggleTree: () -> Unit) {
    val refreshInteraction = remember { MutableInteractionSource() }
    val refreshHovered by refreshInteraction.collectIsHoveredAsState()
    Box(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .background(DevEcoTheme.subtleOverlay)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(AllIconsKeys.Actions.Search, null, Modifier.size(14.dp), tint = DevEcoTheme.muted)
                Spacer(Modifier.width(6.dp))
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) {
                        Text(
                            MyMessageBundle.message("panel.files.filter.hint"),
                            color = DevEcoTheme.muted,
                            fontSize = 11.sp,
                        )
                    }
                    BasicTextField(
                        value = value,
                        onValueChange = { onValue(it.take(200)) },
                        singleLine = true,
                        textStyle = TextStyle(color = DevEcoTheme.foreground, fontSize = 11.sp),
                        cursorBrush = SolidColor(DevEcoTheme.accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            // The refresh action stays at the same right edge, but outside the
            // rounded search frame. The shared 24dp PanelAction would stretch
            // the row, so this local 18dp button keeps the search-box metrics.
            Tooltip(tooltip = { Text(MyMessageBundle.message("panel.files.refresh"), fontSize = 12.sp) }) {
                Box(
                    Modifier
                        .size(18.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (refreshHovered) DevEcoTheme.hover else Color.Transparent)
                        .hoverable(refreshInteraction)
                        .clickable(
                            interactionSource = refreshInteraction,
                            indication = null,
                            onClick = onRefresh,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        AllIconsKeys.Actions.Refresh,
                        MyMessageBundle.message("panel.files.refresh"),
                        Modifier.size(14.dp),
                        tint = DevEcoTheme.muted,
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            ProjectTreeToggle(treeVisible = true, onToggle = onToggleTree)
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun ProjectTreeToggle(treeVisible: Boolean, onToggle: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val tooltip = MyMessageBundle.message(if (treeVisible) "panel.files.tree.hide" else "panel.files.tree.show")
    val button = @Composable {
        Box(
            Modifier
                .size(18.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (hovered) DevEcoTheme.hover else Color.Transparent)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, onClick = onToggle),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (treeVisible) AllIconsKeys.General.HideToolWindow else AllIconsKeys.Actions.ShowAsTree,
                tooltip,
                Modifier.size(14.dp),
                tint = DevEcoTheme.muted,
            )
        }
    }
    if (treeVisible) {
        Tooltip(tooltip = { Text(tooltip, fontSize = 12.sp) }) { button() }
    } else {
        val host = LocalPanelSwingHost.current
        val density = LocalDensity.current
        val textMeasurer = rememberTextMeasurer()
        var anchor by remember { mutableStateOf<Rect?>(null) }
        var popup by remember { mutableStateOf<JBPopup?>(null) }
        Box(Modifier.onGloballyPositioned { anchor = it.boundsInWindow() }) {
            button()
        }
        DisposableEffect(hovered, host, tooltip, anchor) {
            popup?.cancel()
            popup = null
            val bounds = anchor
            if (hovered && host != null && bounds != null) {
                val textLayout = textMeasurer.measure(
                    text = tooltip,
                    style = TextStyle(fontSize = 11.sp, fontFamily = FontFamily.SansSerif),
                    constraints = Constraints(maxWidth = Constraints.Infinity),
                )
                val scale = density.density
                val size = Dimension(
                    ((textLayout.size.width + with(density) { 18.dp.toPx() }) / scale).roundToInt(),
                    ((textLayout.size.height + with(density) { 10.dp.toPx() }) / scale).roundToInt(),
                )
                val content = devEcoComposePanel { TooltipContent(tooltip) }.apply { isOpaque = false }
                val container = JPanel(BorderLayout()).apply {
                    isOpaque = false
                    preferredSize = size
                    minimumSize = size
                    maximumSize = size
                    add(content, BorderLayout.CENTER)
                }
                popup = JBPopupFactory.getInstance()
                    .createComponentPopupBuilder(container, content)
                    .setRequestFocus(false)
                    .setFocusable(false)
                    .setResizable(false)
                    .setMovable(false)
                    .setShowBorder(false)
                    .setShowShadow(false)
                    .setCancelOnClickOutside(true)
                    .setCancelOnOtherWindowOpen(true)
                    .setCancelOnWindowDeactivation(true)
                    .setNormalWindowLevel(true)
                    .setCancelKeyEnabled(false)
                    .setFocusOwners(arrayOf(host))
                    .createPopup()
                    .also { nativePopup ->
                        nativePopup.setSize(size)
                        nativePopup.show(
                            RelativePoint(
                                host,
                                Point(
                                    (bounds.left / scale).roundToInt(),
                                    (bounds.bottom / scale).roundToInt() + 6,
                                ),
                            ),
                        )
                    }
            }
            onDispose { popup?.cancel() }
        }
    }
}

/** Owns the Swing tree and the filtered structure; one instance per composition. */
private class ProjectFileTree(project: Project, private val onPreview: (String) -> Unit) {
    val host = JPanel(BorderLayout())
    private val anchor = Disposer.newDisposable("DevEco panel project files")
    private val root: PsiDirectory? = project.basePath
        ?.let { LocalFileSystem.getInstance().findFileByPath(it.replace('\\', '/')) }
        ?.let { PsiManager.getInstance(project).findDirectory(it) }
    private val structure = root?.let { FilteredProjectStructure(it.virtualFile, it) }
    private var tree: ProjectViewTree? = null
    private var model: StructureTreeModel<FilteredProjectStructure>? = null

    fun attach() {
        val structure = structure ?: return
        val treeModel = StructureTreeModel(structure, anchor)
        val view = ProjectViewTree(AsyncTreeModel(treeModel, anchor))
        val background = EditorColorsManager.getInstance().globalScheme.defaultBackground
        host.background = background
        view.background = background
        // Single click on a file row previews it. Only files are dispatched;
        // directories keep the default expand/collapse behaviour.
        view.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount != 1 || event.button != MouseEvent.BUTTON1) return
                val path = view.getClosestPathForLocation(event.x, event.y) ?: return
                val node = TreeUtil.getLastUserObject(path) as? BasePsiNode<*> ?: return
                val file = node.virtualFile?.takeIf { !it.isDirectory } ?: return
                onPreview(file.path)
            }
        })
        val scrollPane = ScrollPaneFactory.createScrollPane(view)
        scrollPane.background = background
        scrollPane.viewport.background = background
        scrollPane.border = null
        host.add(scrollPane, BorderLayout.CENTER)
        tree = view
        model = treeModel
    }

    fun dispose() {
        host.removeAll()
        Disposer.dispose(anchor)
    }

    /** Project-relative paths (`/`-separated) of every file or dir whose name contains the fragment. */
    fun collectMatches(fragment: String): Set<String> {
        val rootFile = structure?.rootNode?.virtualFile ?: return emptySet()
        val needle = fragment.lowercase()
        val found = HashSet<String>()
        VfsUtilCore.processFilesRecursively(rootFile) { file ->
            val relative = file.path.removePrefix(rootFile.path).trimStart('/').replace('\\', '/')
            val parentDirs = relative.split('/').dropLast(1)
            if (relative.isNotEmpty() && parentDirs.none { it in FILTER_EXCLUDED_DIRS } &&
                file.name.lowercase().contains(needle)
            ) {
                found.add(relative)
            }
            true
        }
        return found
    }

    fun setFilter(matches: Set<String>) {
        structure?.setFilter(matches)
        val view = tree ?: return
        // The rebuilt tree holds only hit paths, so expanding it is cheap; it
        // runs after the model reloaded on its own executor.
        model?.invalidateAsync()?.thenRun {
            if (matches.isNotEmpty()) SwingUtilities.invokeLater { TreeUtil.promiseExpandAll(view) }
        }
    }

    fun revealDirectoryWhenReady(path: String) {
        val target = LocalFileSystem.getInstance().findFileByPathIfCached(path.replace('\\', '/')) ?: return
        if (!target.isDirectory) return
        val view = tree ?: return
        val asyncModel = view.model as? AsyncTreeModel ?: return
        val root = structure?.rootNode ?: return
        asyncModel.getTreePath(root).onSuccess { rootPath ->
            SwingUtilities.invokeLater {
                view.expandPath(rootPath)
                revealDirectory(path)
            }
        }
    }

    private fun revealDirectory(path: String) {
        val target = LocalFileSystem.getInstance().findFileByPathIfCached(path.replace('\\', '/')) ?: return
        if (!target.isDirectory) return
        val view = tree ?: return
        TreeUtil.promiseSelect(view, TreeVisitor { pathToVisit ->
            val file = (TreeUtil.getLastUserObject(pathToVisit) as? BasePsiNode<*>)?.virtualFile
                ?: return@TreeVisitor TreeVisitor.Action.SKIP_CHILDREN
            when {
                file == target -> TreeVisitor.Action.INTERRUPT
                VfsUtilCore.isAncestor(file, target, false) -> TreeVisitor.Action.CONTINUE
                else -> TreeVisitor.Action.SKIP_CHILDREN
            }
        }).onSuccess { selected ->
            SwingUtilities.invokeLater {
                view.expandPath(selected)
                view.selectionPath = selected
                view.scrollPathToVisible(selected)
            }
        }
    }
}

/** [AbstractTreeStructure] over the root that hides non-matching subtrees while a filter is on. */
private class FilteredProjectStructure(rootFile: VirtualFile, root: PsiDirectory) : AbstractTreeStructure() {
    val rootNode = PsiDirectoryNode(root.project, root, ViewSettings.DEFAULT)
    private val projectRootPath = rootFile.path

    @Volatile
    private var matches: Set<String> = emptySet()

    fun setFilter(matches: Set<String>) {
        this.matches = matches
    }

    private fun relativeOf(node: AbstractTreeNode<*>): String =
        (node as? BasePsiNode<*>)?.virtualFile?.path?.removePrefix(projectRootPath)?.trimStart('/')?.replace('\\', '/') ?: ""

    private fun keep(node: AbstractTreeNode<*>): Boolean = nodeMatchesFilter(relativeOf(node), matches)

    override fun getRootElement(): Any = rootNode

    override fun getChildElements(element: Any): Array<Any> =
        (element as AbstractTreeNode<*>).children.filter { keep(it) }.toTypedArray()

    override fun getParentElement(element: Any): Any? = (element as AbstractTreeNode<*>).parent

    override fun createDescriptor(element: Any, parentDescriptor: NodeDescriptor<*>?): NodeDescriptor<*> =
        (element as AbstractTreeNode<*>).also { it.parent = parentDescriptor as? AbstractTreeNode<*> }

    override fun commit() {}

    override fun hasSomethingToCommit(): Boolean = false

    override fun isToBuildChildrenInBackground(element: Any): Boolean = true
}
