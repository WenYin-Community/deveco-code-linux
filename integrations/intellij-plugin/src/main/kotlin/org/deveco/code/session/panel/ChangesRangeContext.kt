package org.deveco.code.session.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.composer.DropdownPositionProvider
import org.deveco.code.util.clickable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import java.awt.Rectangle
import kotlin.math.roundToInt

private const val BRANCH_MENU_WIDTH = 210
private const val BRANCH_MENU_ROW_HEIGHT = 26
private const val BRANCH_MENU_VERTICAL_PADDING = 8
private const val BRANCH_MENU_MIN_HEIGHT = 40
private const val BRANCH_MENU_MAX_HEIGHT = 240

@Composable
internal fun VcsRangeContext(
    store: PanelDataStore,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
) {
    if (!tabState.changesFilter.isVcs) return
    val info = store.vcsInfo ?: return
    val base = store.changesBase
    val branch = info.branch ?: MyMessageBundle.message("panel.changes.vcs.detached")
    LaunchedEffect(info.branch, tabState.branchBaseRef) {
        if (info.branch != null && tabState.branchBaseRef == "refs/heads/${info.branch}") {
            onTabState { it.copy(branchBaseRef = null) }
        }
    }
    val text = when {
        !info.isGit -> MyMessageBundle.message("panel.changes.vcs.nonGit")
        tabState.changesFilter != ChangesFilter.BRANCH -> MyMessageBundle.message(
            "panel.changes.vcs.rangeContext",
            branch,
            MyMessageBundle.message(tabState.changesFilter.comparisonKey),
        )
        base?.state == "ok" && !base.name.isNullOrBlank() -> MyMessageBundle.message(
            "panel.changes.vcs.context",
            base.name,
            branch,
        )
        else -> MyMessageBundle.message("panel.changes.vcs.resolvingBase", branch)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            color = DevEcoTheme.muted,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (info.isGit && tabState.changesFilter == ChangesFilter.BRANCH) {
            BranchBaseMenu(store, tabState, onTabState)
        }
    }
}

@Composable
private fun BranchBaseMenu(
    store: PanelDataStore,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
) {
    val host = LocalPanelSwingHost.current
    val density = LocalDensity.current
    var anchor by remember { mutableStateOf<Rect?>(null) }
    var popup by remember { mutableStateOf<JBPopup?>(null) }
    val options = store.vcsBaseOptions
    val optionsFailed = store.vcsBaseOptionsFailed
    val optionsLoading = store.vcsBaseOptionsLoading
    val optionsLoaded = store.vcsBaseOptionsLoaded
    val itemCount = options.size +
        (if (optionsFailed) 1 else 0) +
        (if (optionsLoading && options.isEmpty()) 1 else 0)

    fun closePopup() {
        val current = popup
        popup = null
        current?.cancel()
    }

    fun openPopup() {
        val hostComponent = host ?: return
        val anchorBounds = anchor ?: return
        val bounds = branchBasePopupBounds(
            anchor = anchorBounds,
            density = density.density,
            hostWidth = hostComponent.width,
            hostHeight = hostComponent.height,
            width = BRANCH_MENU_WIDTH,
            height = branchBaseMenuHeight(itemCount),
        )
        closePopup()
        lateinit var created: JBPopup
        created = showPanelPopup(hostComponent, bounds) { dismiss ->
            BranchBaseMenuContent(
                store = store,
                tabState = tabState,
                onTabState = onTabState,
                onDismiss = {
                    if (popup === created) closePopup() else dismiss()
                },
            )
        }
        created.addListener(object : JBPopupListener {
            override fun onClosed(event: LightweightWindowEvent) {
                if (popup === created) popup = null
            }
        })
        popup = created
    }

    // The hosted Compose content already recomposes on option changes; follow the
    // row count by resizing the shown popup instead of cancelling and rebuilding it.
    LaunchedEffect(itemCount) {
        val current = popup ?: return@LaunchedEffect
        resizePanelPopup(current, BRANCH_MENU_WIDTH, branchBaseMenuHeight(itemCount))
    }
    // Options were cleared or never loaded while the menu is open: fetch them
    // automatically instead of leaving an empty popup behind.
    LaunchedEffect(optionsLoaded, optionsLoading, optionsFailed, popup != null) {
        if (popup != null && !optionsLoaded && !optionsLoading && !optionsFailed) {
            store.loadVcsBaseOptions()
        }
    }
    DisposableEffect(Unit) {
        onDispose { popup?.cancel() }
    }

    Box(Modifier.onGloballyPositioned { anchor = it.boundsInWindow() }) {
        Row(
            Modifier.clickable {
                store.loadVcsBaseOptions()
                openPopup()
            }.padding(horizontal = 4.dp),
        ) {
            Text(MyMessageBundle.message("panel.changes.base.choose"), color = DevEcoTheme.muted, fontSize = 10.sp)
            Icon(
                key = AllIconsKeys.General.ArrowDown,
                contentDescription = MyMessageBundle.message("panel.changes.base.choose"),
                modifier = Modifier.size(9.dp),
                tint = DevEcoTheme.muted,
            )
        }
    }
}

@Composable
private fun BranchBaseMenuContent(
    store: PanelDataStore,
    tabState: PanelTabState,
    onTabState: ((PanelTabState) -> PanelTabState) -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().background(
            DevEcoTheme.popupBackground,
            RoundedCornerShape(6.dp),
        ).border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(6.dp))
            .verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
    ) {
        if (store.vcsBaseOptionsLoading && store.vcsBaseOptions.isEmpty()) {
            ChangesBaseItem(MyMessageBundle.message("panel.changes.loading"), false) {}
        }
        store.vcsBaseOptions.forEach { option ->
            ChangesBaseItem(
                label = option.name + if (option.kind == "local") {
                    " · ${MyMessageBundle.message("panel.changes.base.local")}"
                } else {
                    ""
                },
                selected = option.ref == tabState.branchBaseRef ||
                    (tabState.branchBaseRef == null && option.isDefault),
            ) {
                onDismiss()
                onTabState { it.copy(branchBaseRef = if (option.isDefault) null else option.ref) }
            }
        }
        if (store.vcsBaseOptionsFailed) {
            ChangesBaseItem(MyMessageBundle.message("panel.changes.base.retry"), false) {
                store.loadVcsBaseOptions()
            }
        }
    }
}

internal fun branchBaseMenuHeight(itemCount: Int): Int =
    (BRANCH_MENU_ROW_HEIGHT * itemCount + BRANCH_MENU_VERTICAL_PADDING)
        .coerceIn(BRANCH_MENU_MIN_HEIGHT, BRANCH_MENU_MAX_HEIGHT)

internal fun branchBasePopupBounds(
    anchor: Rect,
    density: Float,
    hostWidth: Int,
    hostHeight: Int,
    width: Int,
    height: Int,
): Rectangle {
    val scale = density.takeIf { it > 0f } ?: 1f
    val logicalAnchor = IntRect(
        left = (anchor.left / scale).roundToInt(),
        top = (anchor.top / scale).roundToInt(),
        right = (anchor.right / scale).roundToInt(),
        bottom = (anchor.bottom / scale).roundToInt(),
    )
    val offset = DropdownPositionProvider(
        endAligned = true,
        flipOnOverflow = true,
        preferBelow = true,
    ).calculatePosition(
        anchorBounds = logicalAnchor,
        windowSize = IntSize(hostWidth, hostHeight),
        layoutDirection = LayoutDirection.Ltr,
        popupContentSize = IntSize(width, height),
    )
    return Rectangle(offset.x, offset.y, width, height)
}

internal fun changesRangePopupBounds(
    anchor: Rect,
    density: Float,
    hostWidth: Int,
    hostHeight: Int,
    width: Int,
    height: Int,
): Rectangle {
    val scale = density.takeIf { it > 0f } ?: 1f
    val left = (anchor.left / scale).roundToInt()
    val top = (anchor.top / scale).roundToInt()
    val bottom = (anchor.bottom / scale).roundToInt()
    val below = bottom + 4
    val above = top - height - 4
    val y = if (below + height <= hostHeight || above < 0) below else above
    return Rectangle(
        left.coerceIn(0, maxOf(0, hostWidth - width)),
        y.coerceIn(0, maxOf(0, hostHeight - height)),
        width,
        height,
    )
}

@Composable
private fun ChangesBaseItem(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (selected) "✓" else "",
            color = DevEcoTheme.muted,
            fontSize = 10.sp,
            modifier = Modifier.width(14.dp),
        )
        Text(
            label,
            color = DevEcoTheme.foreground,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
