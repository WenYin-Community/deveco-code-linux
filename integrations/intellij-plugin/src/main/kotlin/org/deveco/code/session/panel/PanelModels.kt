package org.deveco.code.session.panel

import org.deveco.code.MyMessageBundle

/** Tab kinds the extension panel can host (§1). */
internal enum class PanelTabType { BLANK, CHANGES, BROWSER, TERMINAL, SIDE_CHAT, PROJECT_FILES, ARTIFACTS, SUBAGENTS }

/**
 * Range the changes view lists, matching the reference menu one-to-one:
 * 上一轮 / 未提交 / 未暂存 / 已暂存 / 已提交 / 分支.
 *
 * [vcsMode] is the backend's `Vcs.Mode` for the repository ranges. `UNCOMMITTED`
 * and `UNSTAGED` also answer in a project without git (there is no index, so both
 * describe everything the worktree holds since the session started), which is why
 * no entry is ever disabled — a range with nothing to show simply lists nothing.
 */
internal enum class ChangesFilter(val vcsMode: String?) {
    LAST_TURN(null),
    UNCOMMITTED("git"),
    UNSTAGED("unstaged"),
    STAGED("staged"),
    COMMITTED("committed"),
    BRANCH("branch"),
    ;

    val isVcs: Boolean get() = vcsMode != null

    /** Worktree ranges the session's own records can stand in for without git. */
    val sessionFallback: Boolean
        get() = this == UNCOMMITTED || this == UNSTAGED
}

/**
 * One tab. Identity is [id] only, so a title change never rebuilds the tab.
 * Per-tab content (browser address, terminal shell, side-chat session) lives in
 * [PanelTabState] or in the matching host, never in a second field here.
 */
internal data class PanelTab(val id: String, val type: PanelTabType, val title: String)

/** Per-tab UI state kept across session switches and tab activation. */
internal data class PanelTabState(
    val selectedPath: String? = null,
    // Changes view: share of the width the file list keeps (v8). Default is the
    // 36/64 split the fixed layout used before the divider became draggable.
    val listFraction: Float = 0.36f,
    // Changes view: path fragment filter ("" = no filter).
    val listFilter: String = "",
    // Changes view: the card/tab opens on the turn the user just finished.
    val changesFilter: ChangesFilter = ChangesFilter.LAST_TURN,
    // Only rebuildable identifiers live here (§7.8): the live browser, shell and
    // side-chat controller are owned by the tab, never by persisted state.
    val url: String? = null,
    val sideChatSessionId: String? = null,
    // Subagent view: null identity is the list tab; a child session id makes
    // this tab that child's transcript (one panel tab per child). The owner is
    // the session whose subagents this tab shows: null for the main chat, a
    // side-chat session id otherwise, so tabs never mix conversations. The
    // last-child record survives the in-place revert to the list, so reopening
    // that child lands back on this tab instead of stacking a new one.
    val subagentSessionId: String? = null,
    val subagentOwnerSessionId: String? = null,
    val subagentLastSessionId: String? = null,
    val sideChatInheritedMessages: Int? = null,
    val previewPath: String? = null,
    val previewSource: PanelTabType? = null,
    val draft: String = "",
    val anchorMessageId: String? = null,
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemOffset: Int = 0,
    val followTail: Boolean = true,
)

/** Panel-wide state, persisted per session through SessionViewState (§7.8). */
internal data class PanelState(
    val opened: Boolean = false,
    val tabs: List<PanelTab> = emptyList(),
    val activeTabId: String? = null,
    // Splitter proportion (share of the editor width the conversation keeps),
    // stored exactly as OnePixelSplitter reports it so restoring is lossless.
    val proportion: Float = PanelMetrics.DEFAULT_PROPORTION,
    val fullscreen: Boolean = false,
    val tabStates: Map<String, PanelTabState> = emptyMap(),
    // Browser-tab navigation history. Page history stays inside CEF; this list
    // only supplies the fallback where a new browser tab has no page history:
    // Back/Forward then switch to the adjacent tab without closing either one.
    val browserHistory: List<String> = emptyList(),
    val browserHistoryIndex: Int = -1,
) {
    val activeTab: PanelTab? get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()

    fun tabState(tabId: String): PanelTabState = tabStates[tabId] ?: PanelTabState()
}

/** Central tuning values (§7.4/§7.7); no magic numbers scattered in the views. */
internal object PanelMetrics {
    // Splitter proportion is the conversation's share, so the panel's own share
    // is 1 - proportion: default 45% panel, clamped to 25%..75% (§7.4).
    const val DEFAULT_PROPORTION = 0.55f
    const val MIN_PROPORTION = 0.25f
    const val MAX_PROPORTION = 0.75f
    const val PANEL_MIN_WIDTH_DP = 360
    const val TAB_MAX_TITLE_WIDTH_DP = 188
    const val COLLAPSED_PROPORTION = 0.999f
    const val FULLSCREEN_PROPORTION = 0.001f
    const val CHANGES_LIST_MIN_WIDTH_DP = 180
    const val DIFF_MIN_WIDTH_DP = 240
    const val REFRESH_DEBOUNCE_MS = 300L
}

internal enum class ChangeStatus { ADDED, MODIFIED, DELETED }

/** One changed file in the session window (§9.1). */
internal data class ChangeEntry(
    val path: String,
    val status: ChangeStatus,
    val additions: Int,
    val deletions: Int,
    val beforeText: String?,
    val afterText: String?,
    /**
     * True only when [beforeText]/[afterText] are complete file contents.
     * A unified hunk is still useful for showing a diff, but cannot be used as
     * an undo snapshot: writing it back would truncate the rest of the file.
     */
    val hasFullSnapshot: Boolean = false,
) {
    val name: String get() = panelFileName(path)
    val directory: String get() = path.replace('\\', '/').substringBeforeLast('/', "")
}

/**
 * Whole-file text to write when undoing one change card.
 * Null means the card has no complete snapshot and must not be written.
 */
internal fun ChangeEntry.undoText(): String? {
    if (!hasFullSnapshot) return null
    return if (status == ChangeStatus.ADDED) "" else beforeText
}

internal fun panelFileName(path: String): String = path.replace('\\', '/').trimEnd('/').substringAfterLast('/')

internal object PanelTitles {
    fun of(type: PanelTabType): String = when (type) {
        PanelTabType.BLANK -> MyMessageBundle.message("panel.tab.new")
        PanelTabType.CHANGES -> MyMessageBundle.message("panel.tab.changes")
        PanelTabType.BROWSER -> MyMessageBundle.message("panel.tab.browser")
        PanelTabType.TERMINAL -> MyMessageBundle.message("panel.tab.terminal")
        PanelTabType.SIDE_CHAT -> MyMessageBundle.message("panel.tab.sidechat")
        PanelTabType.PROJECT_FILES -> MyMessageBundle.message("panel.tab.files")
        PanelTabType.ARTIFACTS -> MyMessageBundle.message("panel.tab.artifacts")
        PanelTabType.SUBAGENTS -> MyMessageBundle.message("panel.tab.subagents")
    }
}

/** Localized label of a changes range; kept next to the enum so every caller agrees. */
internal val ChangesFilter.title: String
    get() = MyMessageBundle.message(
        when (this) {
            ChangesFilter.LAST_TURN -> "panel.changes.range.lastTurn"
            ChangesFilter.UNCOMMITTED -> "panel.changes.range.uncommitted"
            ChangesFilter.UNSTAGED -> "panel.changes.range.unstaged"
            ChangesFilter.STAGED -> "panel.changes.range.staged"
            ChangesFilter.COMMITTED -> "panel.changes.range.committed"
            ChangesFilter.BRANCH -> "panel.changes.range.branch"
        },
    )
