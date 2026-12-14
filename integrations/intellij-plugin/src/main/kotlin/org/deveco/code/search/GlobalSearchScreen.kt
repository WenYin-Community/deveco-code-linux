package org.deveco.code.search

import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.deveco.code.DevEcoIcon
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.ui.messages.FileIcon
import org.deveco.code.sessions.ui.searchResultTimestamp
import org.deveco.code.util.clickable
import org.deveco.code.util.errorMessage
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icons.AllIconsKeys

@Composable
internal fun GlobalSearchScreen(
    project: Project,
    service: AcpClientService,
    onClose: () -> Unit,
    onOpenSession: (String, String, Boolean) -> Unit,
    onOpenArtifact: (String) -> Unit,
    onOpenSettings: (String, String?) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(GlobalSearchKind.ALL) }
    var result by remember { mutableStateOf(GlobalSearchResult()) }
    var projectFileHits by remember { mutableStateOf(emptyList<GlobalSearchFileHit>()) }
    var recentSearches by remember(project) { mutableStateOf(RecentSearchStore.load(project)) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var selectedIndex by remember { mutableIntStateOf(0) }
    var scopeFilter by remember { mutableStateOf<GlobalSearchScope?>(null) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }
    LaunchedEffect(query, tab, scopeFilter?.key, refresh) {
        if (query.isBlank()) {
            result = GlobalSearchResult()
            projectFileHits = emptyList()
            error = null
            loading = false
            selectedIndex = 0
            return@LaunchedEffect
        }
        if (tab == GlobalSearchKind.SETTINGS) {
            result = GlobalSearchResult()
            projectFileHits = emptyList()
            error = null
            loading = false
            selectedIndex = 0
            return@LaunchedEffect
        }
        delay(180)
        loading = true
        error = null
        try {
            val searchFiles = tab == GlobalSearchKind.ALL || tab == GlobalSearchKind.ARTIFACT
            val backendSearch = async(Dispatchers.IO) {
                try {
                    Result.success(
                        service.globalSearch(
                            query = query.trim(),
                            kind = tab.wire,
                            workspaceId = scopeFilter?.workspaceID,
                            limit = if (tab == GlobalSearchKind.ALL) 20 else 100,
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
            }
            val fileSearch: Deferred<List<GlobalSearchFileHit>>? = if (searchFiles) {
                async<List<GlobalSearchFileHit>>(Dispatchers.Default) {
                    runCatching {
                        ReadAction.compute<List<GlobalSearchFileHit>, RuntimeException> {
                            searchWorkspaceFiles(
                                project = project,
                                query = query,
                                limit = if (tab == GlobalSearchKind.ALL) 20 else 80,
                            )
                        }
                    }.getOrElse { emptyList() }
                }
            } else {
                null
            }
            val backendResult = backendSearch.await()
            val backendFailure = backendResult.exceptionOrNull()
            result = backendResult.getOrDefault(GlobalSearchResult())
            projectFileHits = fileSearch?.await().orEmpty()
            error = backendFailure?.let(::errorMessage)
            selectedIndex = 0
            loading = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = errorMessage(failure)
            loading = false
        }
    }

    val settings = remember(query, tab) {
        if (tab == GlobalSearchKind.ALL || tab == GlobalSearchKind.SETTINGS) {
            searchSettings(query)
        } else {
            emptyList()
        }
    }
    val visibleRecentSearches = remember(recentSearches, tab) {
        if (tab == GlobalSearchKind.ALL) {
            recentSearches
        } else {
            recentSearches.filter { it.kind == tab }
        }
    }
    val rows = remember(result, projectFileHits, tab, scopeFilter, query, visibleRecentSearches, settings) {
        when {
            query.isBlank() && tab == GlobalSearchKind.SETTINGS -> settings.map(SearchDisplayRow::Setting)

            query.isBlank() -> if (visibleRecentSearches.isEmpty()) {
                emptyList()
            } else {
                buildList {
                    add(SearchDisplayRow.RecentSection(visibleRecentSearches.size))
                    visibleRecentSearches.forEach { add(SearchDisplayRow.Recent(it)) }
                }
            }

            else -> displayRows(
                result = result,
                projectFileHits = projectFileHits,
                settings = settings,
                tab = tab,
                scopeFilter = scopeFilter,
            )
        }
    }
    val selectable = remember(rows) { rows.filter { it.selectable } }
    val selected = selectable.getOrNull(selectedIndex)
    val selectRow: (SearchDisplayRow) -> Unit = { row ->
        val index = selectable.indexOf(row)
        if (index >= 0) selectedIndex = index
    }
    LaunchedEffect(selectable.size) {
        if (selectable.isNotEmpty() && selectedIndex > selectable.lastIndex) {
            selectedIndex = selectable.lastIndex
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(selected, rows) {
        val index = rows.indexOf(selected)
        if (index >= 0) listState.animateScrollToItem(index)
    }
    val rememberSearch: (String, GlobalSearchKind) -> Unit = { preview, kind ->
        if (query.isNotBlank()) {
            recentSearches = RecentSearchStore.record(project, query, preview, kind)
        }
    }
    val activate: (SearchDisplayRow) -> Unit = { row ->
        when (row) {
            is SearchDisplayRow.Recent -> {
                query = row.entry.query
                selectedIndex = 0
            }

            is SearchDisplayRow.Session -> {
                rememberSearch(row.hit.snippet.ifBlank { row.hit.title }, GlobalSearchKind.SESSION)
                onOpenSession(row.hit.sessionID, row.hit.title, row.hit.archived)
            }

            is SearchDisplayRow.Setting -> {
                rememberSearch(row.hit.title, GlobalSearchKind.SETTINGS)
                onOpenSettings(row.hit.id, row.hit.filter)
            }

            is SearchDisplayRow.File -> {
                rememberSearch(row.hit.relativePath, GlobalSearchKind.ARTIFACT)
                onOpenArtifact(row.hit.path)
            }

            is SearchDisplayRow.ViewAll -> {
                tab = row.kind
                selectedIndex = 0
            }

            is SearchDisplayRow.Section, is SearchDisplayRow.RecentSection -> Unit
        }
    }
    val switchTab: (GlobalSearchKind) -> Unit = { next ->
        tab = next
        selectedIndex = 0
        if (next != GlobalSearchKind.SESSION) scopeFilter = null
    }
    Column(
        Modifier.fillMaxSize()
            .background(DevEcoTheme.searchDialogBackground)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    event.key == Key.Escape -> {
                        onClose()
                        true
                    }

                    event.key == Key.Tab -> {
                        val entries = GlobalSearchKind.entries
                        val step = if (event.isShiftPressed) -1 else 1
                        switchTab(entries[(tab.ordinal + step + entries.size) % entries.size])
                        true
                    }

                    event.key == Key.DirectionDown -> {
                        if (selectable.isNotEmpty()) {
                            selectedIndex = (selectedIndex + 1).coerceAtMost(selectable.lastIndex)
                        }
                        true
                    }

                    event.key == Key.DirectionUp -> {
                        if (selectable.isNotEmpty()) {
                            selectedIndex = (selectedIndex - 1).coerceAtLeast(0)
                        }
                        true
                    }

                    event.key == Key.Enter || event.key == Key.NumPadEnter -> {
                        selected?.let(activate)
                        selected != null
                    }

                    else -> false
                }
            },
    ) {
        SearchField(
            query = query,
            onQueryChange = {
                query = it
                selectedIndex = 0
            },
            focusRequester = focusRequester,
            onClear = {
                query = ""
                focusRequester.requestFocus()
            },
        )
        SearchTabBar(selected = tab, onSelect = switchTab)
        scopeFilter?.let { scope ->
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .background(DevEcoTheme.subtleOverlay)
                        .padding(start = 8.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        MyMessageBundle.message("search.global.scopeFilter", scope.displayName),
                        color = DevEcoTheme.muted,
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "×",
                        color = DevEcoTheme.muted,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable {
                            scopeFilter = null
                            selectedIndex = 0
                        }.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when {
                query.isBlank() && rows.isEmpty() -> SearchPromptState()

                loading && rows.isEmpty() -> SearchStatusState(MyMessageBundle.message("search.global.loading"))
                error != null && rows.isEmpty() -> SearchErrorState(error.orEmpty()) {
                    refresh++
                }

                rows.isEmpty() -> SearchEmptyState(
                    title = MyMessageBundle.message("search.global.empty"),
                    hint = MyMessageBundle.message("search.global.empty.hint"),
                )

                else -> {
                    Box(
                        Modifier.fillMaxSize()
                            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp),
                    ) {
                        LazyColumn(
                            Modifier.fillMaxSize(),
                            state = listState,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                        ) {
                            items(rows, key = { it.key }) { row ->
                                when (row) {
                                    is SearchDisplayRow.Section -> SectionHeader(row.kind, row.count)
                                    is SearchDisplayRow.RecentSection -> SectionLabel(
                                        MyMessageBundle.message("search.global.recentSearches"),
                                        row.count,
                                    )

                                    is SearchDisplayRow.ViewAll -> ViewAllRow(
                                        kind = row.kind,
                                        count = row.count,
                                        selected = selected == row,
                                        onClick = { activate(row) },
                                        onHover = { selectRow(row) },
                                    )

                                    is SearchDisplayRow.Recent -> RecentSearchRow(
                                        entry = row.entry,
                                        selected = selected == row,
                                        onClick = { activate(row) },
                                        onHover = { selectRow(row) },
                                    )

                                    is SearchDisplayRow.Session -> SessionResultRow(
                                        hit = row.hit,
                                        query = query,
                                        selected = selected == row,
                                        onClick = { activate(row) },
                                        onHover = { selectRow(row) },
                                    )

                                    is SearchDisplayRow.Setting -> SettingResultRow(
                                        hit = row.hit,
                                        query = query,
                                        selected = selected == row,
                                        onClick = { activate(row) },
                                        onHover = { selectRow(row) },
                                    )

                                    is SearchDisplayRow.File -> FileResultRow(
                                        hit = row.hit,
                                        query = query,
                                        selected = selected == row,
                                        onClick = { activate(row) },
                                        onHover = { selectRow(row) },
                                    )
                                }
                            }
                        }
                        if (listState.layoutInfo.totalItemsCount > 0) {
                            VerticalScrollbar(
                                adapter = rememberScrollbarAdapter(listState),
                                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 4.dp),
                                style = ScrollbarStyle(
                                    minimalHeight = 16.dp,
                                    thickness = 6.dp,
                                    shape = RoundedCornerShape(3.dp),
                                    hoverDurationMillis = 300,
                                    unhoverColor = DevEcoTheme.scrollbarThumb,
                                    hoverColor = DevEcoTheme.scrollbarThumbHover,
                                ),
                            )
                        }
                    }
                }
            }
        }
        SearchShortcutFooter()
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun SearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    focusRequester: FocusRequester,
    onClear: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(54.dp).padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.weight(1f).focusRequester(focusRequester),
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(
                color = DevEcoTheme.foreground,
                fontSize = 17.sp,
                fontWeight = FontWeight.Normal,
            ),
            cursorBrush = SolidColor(DevEcoTheme.accent),
            decorationBox = { inner ->
                Box {
                    if (query.isBlank()) {
                        Text(
                            MyMessageBundle.message("search.global.placeholder"),
                            color = DevEcoTheme.muted.copy(alpha = 0.72f),
                            fontSize = 17.sp,
                        )
                    }
                    inner()
                }
            },
        )
        if (query.isNotEmpty()) {
            Spacer(Modifier.width(10.dp))
            var clearHovered by remember { mutableStateOf(false) }
            Tooltip(tooltip = { Text(MyMessageBundle.message("search.global.clear"), fontSize = 12.sp) }) {
                Box(
                    Modifier.size(24.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(
                            if (clearHovered) {
                                DevEcoTheme.subtleOverlay.copy(alpha = 0.7f)
                            } else {
                                androidx.compose.ui.graphics.Color.Transparent
                            },
                        )
                        .clickable(onClick = onClear)
                        .hoverable { clearHovered = it },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        AllIconsKeys.Actions.Close,
                        MyMessageBundle.message("search.global.clear"),
                        Modifier.size(13.dp),
                        tint = DevEcoTheme.muted,
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchTabBar(
    selected: GlobalSearchKind,
    onSelect: (GlobalSearchKind) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(46.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlobalSearchKind.entries.forEach { kind ->
                val active = kind == selected
                var hovered by remember { mutableStateOf(false) }
                Column(
                    Modifier.fillMaxHeight()
                        .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp))
                        .clickable { onSelect(kind) }
                        .hoverable { hovered = it }
                        .padding(horizontal = 12.dp)
                        .drawBehind {
                            if (active) {
                                val stroke = 2.dp.toPx()
                                drawLine(
                                    color = DevEcoTheme.accent,
                                    start = Offset(0f, size.height - stroke / 2),
                                    end = Offset(size.width, size.height - stroke / 2),
                                    strokeWidth = stroke,
                                )
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        MyMessageBundle.message(kind.titleKey),
                        color = when {
                            active -> DevEcoTheme.foreground
                            hovered -> DevEcoTheme.foreground.copy(alpha = 0.88f)
                            else -> DevEcoTheme.muted
                        },
                        fontSize = 14.sp,
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                    )
                }
            }
        }
        DividerLine()
    }
}

@Composable
private fun DividerLine() {
    Box(
        Modifier.fillMaxWidth().height(1.dp)
            .background(DevEcoTheme.popupBorder.copy(alpha = 0.32f)),
    )
}

@Composable
private fun SearchPromptState() {
    Column(
        Modifier.fillMaxSize().padding(top = 72.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            AllIconsKeys.Actions.Search,
            null,
            Modifier.size(26.dp),
            tint = DevEcoTheme.muted.copy(alpha = 0.55f),
        )
        Spacer(Modifier.height(10.dp))
        Text(
            MyMessageBundle.message("search.global.empty.prompt.hint"),
            color = DevEcoTheme.muted.copy(alpha = 0.8f),
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun RecentSearchRow(
    entry: RecentSearchEntry,
    selected: Boolean,
    onClick: () -> Unit,
    onHover: () -> Unit,
) {
    val searched = remember(entry.searchedAt) { searchResultTimestamp(entry.searchedAt) }
    val titleColor = if (selected) DevEcoTheme.searchSelectedForeground else DevEcoTheme.foreground
    val secondaryColor = if (selected) {
        DevEcoTheme.searchSelectedForeground.copy(alpha = 0.78f)
    } else {
        DevEcoTheme.muted.copy(alpha = 0.9f)
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(vertical = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (selected) DevEcoTheme.searchSelectedRow else androidx.compose.ui.graphics.Color.Transparent,
            )
            .clickable(onClick = onClick)
            .hoverable { hovered -> if (hovered) onHover() }
            .padding(start = 8.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        ResultIconBadge(selected) {
            Icon(
                AllIconsKeys.Actions.Search,
                null,
                Modifier.size(14.dp),
                tint = if (selected) DevEcoTheme.searchSelectedForeground else DevEcoTheme.controlIcon,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    entry.query,
                    color = titleColor,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    searched,
                    color = secondaryColor,
                    fontSize = 12.sp,
                    maxLines = 1,
                    textAlign = TextAlign.End,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            if (entry.preview.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    entry.preview,
                    color = secondaryColor,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(kind: GlobalSearchKind, count: Int) {
    SectionLabel(MyMessageBundle.message(kind.titleKey), count)
}

@Composable
private fun SectionLabel(title: String, count: Int? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 10.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            color = DevEcoTheme.muted,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
        if (count != null) {
            Spacer(Modifier.width(6.dp))
            Text("$count", color = DevEcoTheme.muted.copy(alpha = 0.66f), fontSize = 11.sp)
        }
    }
}

@Composable
private fun ViewAllRow(
    kind: GlobalSearchKind,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
    onHover: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (selected) DevEcoTheme.searchSelectedRow else androidx.compose.ui.graphics.Color.Transparent,
            )
            .clickable(onClick = onClick)
            .hoverable { hovered -> if (hovered) onHover() }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            MyMessageBundle.message("search.global.viewAll", count),
            color = DevEcoTheme.accent,
            fontSize = 14.sp,
        )
        Spacer(Modifier.weight(1f))
        Text("›", color = DevEcoTheme.accent, fontSize = 15.sp)
    }
}

@Composable
private fun SessionResultRow(
    hit: GlobalSearchSessionHit,
    query: String,
    selected: Boolean,
    onClick: () -> Unit,
    onHover: () -> Unit,
) {
    val snippet = remember(hit.snippet) { hit.snippet.replace(Regex("\\s+"), " ").trim() }
    val updated = remember(hit.updatedAt) { searchResultTimestamp(hit.updatedAt) }
    val titleColor = if (selected) DevEcoTheme.searchSelectedForeground else DevEcoTheme.foreground
    val secondaryColor = if (selected) {
        DevEcoTheme.searchSelectedForeground.copy(alpha = 0.78f)
    } else {
        DevEcoTheme.muted.copy(alpha = 0.9f)
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(vertical = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (selected) DevEcoTheme.searchSelectedRow else androidx.compose.ui.graphics.Color.Transparent,
            )
            .clickable(onClick = onClick)
            .hoverable { hovered -> if (hovered) onHover() }
            .padding(start = 8.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        ResultIconBadge(selected) {
            DevEcoIcon(
                name = "session-chat",
                modifier = Modifier.size(14.dp),
                tint = if (selected) DevEcoTheme.searchSelectedForeground else DevEcoTheme.controlIcon,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    HighlightedText(
                        text = hit.title,
                        query = query,
                        color = titleColor,
                        fontSize = 15,
                        weight = FontWeight.Normal,
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (hit.archived) {
                        Spacer(Modifier.width(7.dp))
                        Text(
                            MyMessageBundle.message("search.global.archived"),
                            color = secondaryColor,
                            fontSize = 10.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(
                                    if (selected) {
                                        DevEcoTheme.searchSelectedForeground.copy(alpha = 0.14f)
                                    } else {
                                        DevEcoTheme.subtleOverlay
                                    },
                                )
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    updated,
                    color = secondaryColor,
                    fontSize = 12.sp,
                    maxLines = 1,
                    textAlign = TextAlign.End,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            if (snippet.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                HighlightedText(
                    text = snippet,
                    query = query,
                    color = secondaryColor,
                    fontSize = 12,
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun SettingResultRow(
    hit: GlobalSearchSettingHit,
    query: String,
    selected: Boolean,
    onClick: () -> Unit,
    onHover: () -> Unit,
) {
    val titleColor = if (selected) DevEcoTheme.searchSelectedForeground else DevEcoTheme.foreground
    val secondaryColor = if (selected) {
        DevEcoTheme.searchSelectedForeground.copy(alpha = 0.78f)
    } else {
        DevEcoTheme.muted.copy(alpha = 0.9f)
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(vertical = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (selected) DevEcoTheme.searchSelectedRow else androidx.compose.ui.graphics.Color.Transparent,
            )
            .clickable(onClick = onClick)
            .hoverable { hovered -> if (hovered) onHover() }
            .padding(start = 8.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        ResultIconBadge(selected) {
            val tint = if (selected) DevEcoTheme.searchSelectedForeground else DevEcoTheme.controlIcon
            when (hit.icon) {
                GlobalSearchSettingIcon.GENERAL -> Icon(
                    AllIconsKeys.General.Settings,
                    null,
                    Modifier.size(14.dp),
                    tint = tint,
                )

                GlobalSearchSettingIcon.MODEL -> DevEcoIcon(
                    name = "model",
                    modifier = Modifier.size(14.dp),
                    tint = tint,
                )

                GlobalSearchSettingIcon.MCP -> DevEcoIcon(
                    name = "mcp",
                    modifier = Modifier.size(14.dp),
                    tint = tint,
                )

                GlobalSearchSettingIcon.SKILL -> DevEcoIcon(
                    name = "skill",
                    modifier = Modifier.size(14.dp),
                    tint = tint,
                )

                GlobalSearchSettingIcon.ARCHIVE -> DevEcoIcon(
                    name = "session-archive",
                    modifier = Modifier.size(14.dp),
                    tint = tint,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            HighlightedText(
                text = hit.title,
                query = query,
                color = titleColor,
                fontSize = 15,
                weight = FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(2.dp))
            HighlightedText(
                text = hit.description,
                query = query,
                color = secondaryColor,
                fontSize = 12,
                maxLines = 1,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun FileResultRow(
    hit: GlobalSearchFileHit,
    query: String,
    selected: Boolean,
    onClick: () -> Unit,
    onHover: () -> Unit,
) {
    val titleColor = if (selected) DevEcoTheme.searchSelectedForeground else DevEcoTheme.foreground
    val secondaryColor = if (selected) {
        DevEcoTheme.searchSelectedForeground.copy(alpha = 0.78f)
    } else {
        DevEcoTheme.muted.copy(alpha = 0.9f)
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(vertical = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (selected) DevEcoTheme.searchSelectedRow else androidx.compose.ui.graphics.Color.Transparent,
            )
            .clickable(onClick = onClick)
            .hoverable { hovered -> if (hovered) onHover() }
            .padding(start = 8.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        ResultIconBadge(selected) {
            FileIcon(hit.path, Modifier.size(15.dp))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            HighlightedText(
                text = hit.name,
                query = query,
                color = titleColor,
                fontSize = 15,
                weight = FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(2.dp))
            HighlightedText(
                text = hit.relativePath,
                query = query,
                color = secondaryColor,
                fontSize = 12,
                maxLines = 1,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ResultIconBadge(selected: Boolean, content: @Composable () -> Unit) {
    Box(
        Modifier.size(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(
                if (selected) {
                    DevEcoTheme.searchSelectedForeground.copy(alpha = 0.16f)
                } else {
                    DevEcoTheme.subtleOverlay.copy(alpha = 0.9f)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun HighlightedText(
    text: String,
    query: String,
    color: androidx.compose.ui.graphics.Color,
    fontSize: Int,
    weight: FontWeight = FontWeight.Normal,
    maxLines: Int = Int.MAX_VALUE,
    modifier: Modifier = Modifier,
) {
    BasicText(
        text = highlighted(text, query),
        modifier = modifier,
        style = TextStyle(
            color = color,
            fontSize = fontSize.sp,
            fontWeight = weight,
        ),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

private fun highlighted(text: String, query: String): AnnotatedString {
    val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (terms.isEmpty()) return AnnotatedString(text)
    val builder = AnnotatedString.Builder(text)
    val lower = text.lowercase()
    terms.forEach { term ->
        var from = 0
        while (from < lower.length) {
            val index = lower.indexOf(term, from)
            if (index < 0) break
            builder.addStyle(
                SpanStyle(
                    background = DevEcoTheme.searchHighlight,
                    color = DevEcoTheme.searchHighlightForeground,
                ),
                index,
                index + term.length,
            )
            from = index + term.length
        }
    }
    return builder.toAnnotatedString()
}
