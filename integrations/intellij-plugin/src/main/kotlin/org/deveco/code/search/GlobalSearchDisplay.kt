package org.deveco.code.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.util.clickable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

internal sealed interface SearchDisplayRow {
    val key: String
    val selectable: Boolean

    data class Section(val kind: GlobalSearchKind, val count: Int) : SearchDisplayRow {
        override val key = "section:${kind.wire}"
        override val selectable = false
    }

    data class RecentSection(val count: Int) : SearchDisplayRow {
        override val key = "section:recent"
        override val selectable = false
    }

    data class Recent(val entry: RecentSearchEntry) : SearchDisplayRow {
        override val key = "recent:${entry.kind.wire}:${entry.query.lowercase()}:${entry.searchedAt}"
        override val selectable = true
    }

    data class ViewAll(val kind: GlobalSearchKind, val count: Int) : SearchDisplayRow {
        override val key = "viewall:${kind.wire}"
        override val selectable = true
    }

    data class Session(val hit: GlobalSearchSessionHit) : SearchDisplayRow {
        override val key = "session:${hit.sessionID}"
        override val selectable = true
    }

    data class Setting(val hit: GlobalSearchSettingHit) : SearchDisplayRow {
        override val key = "setting:${hit.id}:${hit.order}"
        override val selectable = true
    }

    data class File(val hit: GlobalSearchFileHit) : SearchDisplayRow {
        override val key = "file:${hit.path}"
        override val selectable = true
    }
}

internal fun displayRows(
    result: GlobalSearchResult,
    projectFileHits: List<GlobalSearchFileHit>,
    settings: List<GlobalSearchSettingHit>,
    tab: GlobalSearchKind,
    scopeFilter: GlobalSearchScope?,
): List<SearchDisplayRow> {
    val sessions = result.sessions.filter { scopeFilter == null || it.scope.key == scopeFilter.key }
    val scopeDirectory = scopeFilter?.directory?.replace('\\', '/')?.trimEnd('/').orEmpty()
    val files = (projectFileHits + result.artifacts.map {
        GlobalSearchFileHit(it.name, it.path, it.relativePath)
    })
        .filter {
            scopeDirectory.isBlank() ||
                it.path.replace('\\', '/').startsWith("$scopeDirectory/")
        }
        .distinctBy { it.path }
    val sessionTotal = if (scopeFilter == null) result.totals.sessions else sessions.size
    val rows = mutableListOf<SearchDisplayRow>()
    fun addSection(kind: GlobalSearchKind, total: Int, items: List<SearchDisplayRow>) {
        if (total == 0) return
        if (tab == GlobalSearchKind.ALL) rows += SearchDisplayRow.Section(kind, total)
        rows += if (tab == GlobalSearchKind.ALL) items.take(3) else items
        if (tab == GlobalSearchKind.ALL && total > 3) rows += SearchDisplayRow.ViewAll(kind, total)
    }
    if (tab == GlobalSearchKind.ALL || tab == GlobalSearchKind.SESSION) {
        addSection(GlobalSearchKind.SESSION, sessionTotal, sessions.map(SearchDisplayRow::Session))
    }
    if (tab == GlobalSearchKind.ALL || tab == GlobalSearchKind.ARTIFACT) {
        addSection(GlobalSearchKind.ARTIFACT, files.size, files.map(SearchDisplayRow::File))
    }
    if (tab == GlobalSearchKind.ALL || tab == GlobalSearchKind.SETTINGS) {
        addSection(GlobalSearchKind.SETTINGS, settings.size, settings.map(SearchDisplayRow::Setting))
    }
    return rows
}

@Composable
internal fun SearchEmptyState(title: String, hint: String) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(AllIconsKeys.Actions.Search, null, Modifier.size(28.dp), tint = DevEcoTheme.muted.copy(alpha = 0.55f))
        Spacer(Modifier.height(10.dp))
        Text(title, color = DevEcoTheme.foreground, fontSize = 13.sp)
        Spacer(Modifier.height(5.dp))
        Text(hint, color = DevEcoTheme.muted, fontSize = 11.sp)
    }
}

@Composable
internal fun SearchStatusState(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = DevEcoTheme.muted, fontSize = 12.sp)
    }
}

@Composable
internal fun SearchErrorState(error: String, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(MyMessageBundle.message("search.global.failed"), color = DevEcoTheme.foreground, fontSize = 13.sp)
        Spacer(Modifier.height(5.dp))
        Text(error, color = DevEcoTheme.muted, fontSize = 11.sp, maxLines = 3)
        Spacer(Modifier.height(12.dp))
        Text(
            MyMessageBundle.message("search.global.retry"),
            color = DevEcoTheme.accent,
            fontSize = 12.sp,
            modifier = Modifier.clickable(onClick = onRetry).padding(6.dp),
        )
    }
}
