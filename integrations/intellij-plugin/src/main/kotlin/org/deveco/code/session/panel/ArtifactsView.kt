package org.deveco.code.session.panel

import org.deveco.code.util.clickable
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.messages.FileIcon
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

@Composable
internal fun ArtifactsView(state: SessionArtifactsState, onOpenFile: (String) -> Unit) {
    DisposableEffect(state) {
        state.setVisible(true)
        onDispose { state.setVisible(false) }
    }
    val artifacts = state.entries
    // Four distinguishable states (UX guide §7.1 #2): a failed read must not
    // be presented as "no artifacts".
    if (state.failed && artifacts.isEmpty()) {
        ArtifactsUnavailable { state.refresh() }
        return
    }
    if (state.loading && !state.loaded && artifacts.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(MyMessageBundle.message("panel.artifacts.loading"), color = DevEcoTheme.muted, fontSize = 12.sp)
        }
        return
    }
    if (artifacts.isEmpty()) {
        PanelEmptyState(PanelTabType.ARTIFACTS, "panel.artifacts.empty", "panel.artifacts.empty.hint")
        return
    }
    Column(Modifier.fillMaxSize()) {
        if (state.failed) {
            Row(
                Modifier.fillMaxWidth().background(DevEcoTheme.subtleOverlay).padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    key = AllIconsKeys.General.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = DevEcoTheme.warning,
                )
                Spacer(Modifier.width(6.dp))
                Text(MyMessageBundle.message("panel.changes.stale"), color = DevEcoTheme.muted, fontSize = 11.sp)
            }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(artifacts, key = { it.path }) { entry ->
                Row(
                    Modifier.fillMaxWidth().clickable { onOpenFile(entry.path) }.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FileIcon(entry.path, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(entry.name, color = DevEcoTheme.foreground, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(entry.directory, color = DevEcoTheme.muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (!entry.binary) {
                        DiffCounts(entry.additions, entry.deletions)
                    }
                }
            }
        }
    }
}

/** The read failed: never presented as "no artifacts" (UX guide §7.1 #2). */
@Composable
private fun ArtifactsUnavailable(onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        TabTypeIcon(PanelTabType.ARTIFACTS, Modifier.size(28.dp), DevEcoTheme.muted.copy(alpha = 0.6f))
        Spacer(Modifier.height(12.dp))
        Text(MyMessageBundle.message("panel.changes.failed"), color = DevEcoTheme.foreground, fontSize = 13.sp)
        Spacer(Modifier.height(6.dp))
        Text(MyMessageBundle.message("panel.changes.failed.hint"), color = DevEcoTheme.muted, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        PanelTextButton(MyMessageBundle.message("panel.changes.retry"), onClick = onRetry)
    }
}
