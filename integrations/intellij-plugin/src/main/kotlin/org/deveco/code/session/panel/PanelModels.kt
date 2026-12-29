package org.deveco.code.session.panel

import org.deveco.code.MyMessageBundle

/** Tab kinds the extension panel can host (§1). */
internal enum class PanelTabType { BLANK, CHANGES, BROWSER, TERMINAL, SIDE_CHAT, PROJECT_FILES, ARTIFACTS, SUBAGENTS, FILE }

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
    // Changes view: null selects the backend's automatically resolved base.
    val branchBaseRef: String? = null,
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
    // Changes view: null owner reads the main chat's store; a side-chat
    // session id reads that side chat's own store, so its turns' cards and
    // ranges never describe another conversation's edits.
    val changesOwnerSessionId: String? = null,
    val sideChatInheritedMessages: Int? = null,
    val previewPath: String? = null,
    val previewLine: Int? = null,
    val previewLimit: Int? = null,
    val previewColumn: Int? = null,
    // Bumped whenever a file link opens the preview again:
    // the preview re-runs its read effect when this changes, so a repeat click
    // with unchanged line/limit still re-reads the file.
    val previewNonce: Int = 0,
    val previewSource: PanelTabType? = null,
    val projectTreeVisible: Boolean? = null,
    val projectTreeTargetPath: String? = null,
    val projectTreeTargetNonce: Int = 0,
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
    // Splitter proportion (share of the editor width the conversation keeps).
    // Layout uses the application-wide PanelWidthStore; this copy keeps the
    // persisted state shape compatible.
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

/**
 * Gson bypasses constructors and resolves a missing or unknown enum name to
 * null, so a state file round-tripped through a build that lacks one tab kind
 * restores that tab with a null type — and the panel's exhaustive `when` on
 * the type would then abort the whole session composition. Drop unrestorable
 * tabs once at restore, together with the per-tab state and active id keyed
 * by them; every later reader sees a well-formed panel.
 */
internal fun PanelState.withRestorableTabs(): PanelState {
    if (tabs.all { it.restorable }) return this
    val tabs = tabs.filter { it.restorable }
    val ids = tabs.mapTo(HashSet()) { it.id }
    return copy(
        tabs = tabs,
        activeTabId = activeTabId?.takeIf { it in ids },
        tabStates = tabStates.filterKeys { it in ids },
    )
}

// Read through nullable views: Gson can null any persisted field despite the
// non-null declarations (see withRestorableTabs).
private val PanelTab.restorable: Boolean
    get() = persistedFields().all { it != null }

private fun PanelTab.persistedFields(): List<Any?> = listOf(id, type, title)

/** Central tuning values (§7.4/§7.7); no magic numbers scattered in the views. */
internal object PanelMetrics {
    // Splitter proportion is the conversation's share, so the panel's own share
    // is 1 - proportion: default 45% panel, clamped to 25%..75% (§7.4).
    const val DEFAULT_PROPORTION = 0.55f
    const val MIN_PROPORTION = 0.25f
    const val MAX_PROPORTION = 0.75f
    const val CONVERSATION_MIN_WIDTH_DP = 320
    const val PANEL_MIN_WIDTH_DP = 360
    const val TAB_MAX_TITLE_WIDTH_DP = 188
    const val COLLAPSED_PROPORTION = 0.999f
    const val FULLSCREEN_PROPORTION = 0.001f
    const val CHANGES_LIST_MIN_WIDTH_DP = 180
    const val DIFF_MIN_WIDTH_DP = 240
    const val REFRESH_DEBOUNCE_MS = 300L
}

internal enum class ChangeStatus { ADDED, MODIFIED, DELETED }

internal val ChangeStatus.badge: String
    get() = when (this) {
        ChangeStatus.ADDED -> "A"
        ChangeStatus.MODIFIED -> "M"
        ChangeStatus.DELETED -> "D"
    }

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
    /** Whether the file existed before the turn. Null for old records. */
    val beforeExists: Boolean? = null,
    /** Whether the file existed after the turn. Null for old records. */
    val afterExists: Boolean? = null,
    /** A rename is not representable as one text file; the card is disabled. */
    val isMove: Boolean = false,
    /** Source path for a ledger-recorded move. */
    val previousPath: String? = null,
    /** The range summary reported no line counts (binary file). */
    val binary: Boolean = false,
    /** The detail patch hit the backend size cap. */
    val truncated: Boolean = false,
    /** The detail patch has no text hunk (empty file or mode-only change). */
    val noTextDiff: Boolean = false,
    /** Which independent evidence sources observed this change, strongest first. */
    val evidence: List<ChangeEvidence> = emptyList(),
    /** This row was projected from complete before/after versions in the file ledger. */
    val ledgerManaged: Boolean = false,
    /** The ledger can restore this row as part of its turn or message boundary. */
    val ledgerReversible: Boolean = false,
    /** A later mutation's before version did not equal the recorded after version. */
    val historyDiscontinuous: Boolean = false,
) {
    val name: String get() = panelFileName(path)
    val directory: String get() = path.replace('\\', '/').substringBeforeLast('/', "")
}

/**
 * One complete side of a card. The text is meaningful only when [exists] is
 * true; an existing empty file is `(true, "")`, never `(false, "")`.
 */
internal data class ChangeFileSide(val exists: Boolean, val text: String?)

/**
 * Existence of an old record can be inferred only from tool semantics that
 * unambiguously name the side. MODIFIED keeps both sides; ADDED/DELETED name
 * the missing one. Explicit fields always win.
 */
internal fun ChangeEntry.resolvedBeforeExists(): Boolean? = beforeExists ?: when (status) {
    ChangeStatus.ADDED -> false
    ChangeStatus.MODIFIED, ChangeStatus.DELETED -> true
}

internal fun ChangeEntry.resolvedAfterExists(): Boolean? = afterExists ?: when (status) {
    ChangeStatus.DELETED -> false
    ChangeStatus.MODIFIED, ChangeStatus.ADDED -> true
}

internal fun ChangeEntry.beforeSide(): ChangeFileSide? {
    if (!hasFullSnapshot || isMove) return null
    val exists = resolvedBeforeExists() ?: return null
    val text = beforeText
    if (exists && text == null) return null
    return ChangeFileSide(exists, text.takeIf { exists })
}

internal fun ChangeEntry.afterSide(): ChangeFileSide? {
    if (!hasFullSnapshot || isMove) return null
    val exists = resolvedAfterExists() ?: return null
    val text = afterText
    if (exists && text == null) return null
    return ChangeFileSide(exists, text.takeIf { exists })
}

/** The side the card currently represents, and the side a click switches to. */
internal fun ChangeEntry.leaveSide(undone: Boolean): ChangeFileSide? = if (undone) beforeSide() else afterSide()

internal fun ChangeEntry.targetSide(undone: Boolean): ChangeFileSide? = if (undone) afterSide() else beforeSide()

internal fun ChangeEntry.hasReversibleSides(): Boolean = beforeSide() != null && afterSide() != null

/**
 * Both complete sides are identical: the card has no real state transition.
 * This is the fingerprint of a tracker that read the file after the tool had
 * already written it, so an "undo" would otherwise become a successful no-op.
 */
internal fun ChangeEntry.hasIdenticalSides(): Boolean {
    val before = beforeSide() ?: return false
    val after = afterSide() ?: return false
    return before == after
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
        // FILE tabs carry the file name as their title; this is only the
        // type→label fallback for restored states without one.
        PanelTabType.FILE -> MyMessageBundle.message("panel.tab.files")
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

/** Per-range empty state; the session wording is wrong for worktree/history ranges. */
internal val ChangesFilter.emptyTitleKey: String
    get() = when (this) {
        ChangesFilter.LAST_TURN -> "panel.changes.empty"
        ChangesFilter.UNCOMMITTED -> "panel.changes.range.uncommitted.empty"
        ChangesFilter.UNSTAGED -> "panel.changes.range.unstaged.empty"
        ChangesFilter.STAGED -> "panel.changes.range.staged.empty"
        ChangesFilter.COMMITTED -> "panel.changes.range.committed.empty"
        ChangesFilter.BRANCH -> "panel.changes.range.branch.empty"
    }

internal val ChangesFilter.comparisonKey: String
    get() = when (this) {
        ChangesFilter.UNCOMMITTED -> "panel.changes.comparison.uncommitted"
        ChangesFilter.UNSTAGED -> "panel.changes.comparison.unstaged"
        ChangesFilter.STAGED -> "panel.changes.comparison.staged"
        ChangesFilter.COMMITTED -> "panel.changes.comparison.committed"
        else -> "panel.changes.comparison.uncommitted"
    }

internal val ChangesFilter.emptyHintKey: String
    get() = when (this) {
        ChangesFilter.LAST_TURN -> "panel.changes.empty.hint"
        ChangesFilter.UNCOMMITTED -> "panel.changes.range.uncommitted.empty.hint"
        ChangesFilter.UNSTAGED -> "panel.changes.range.unstaged.empty.hint"
        ChangesFilter.STAGED -> "panel.changes.range.staged.empty.hint"
        ChangesFilter.COMMITTED -> "panel.changes.range.committed.empty.hint"
        ChangesFilter.BRANCH -> "panel.changes.range.branch.empty.hint"
    }

internal val ChangesFilter.failedHintKey: String
    get() = if (isVcs) "panel.changes.range.failed.hint" else "panel.changes.failed.hint"

internal const val CHANGES_NON_GIT_TITLE_KEY = "panel.changes.range.nonGit.empty"
internal const val CHANGES_NON_GIT_HINT_KEY = "panel.changes.range.nonGit.empty.hint"
