package org.deveco.code.skill.market

import java.nio.file.Path

/** Marketplace tag. Only "HMOS" and "DevEco" are consumed by the Skill tab. */
data class MarketTag(val id: String, val name: String)

/** Marketplace skill (list item; UI and install share it); a missing id/enName drops the entry. */
data class MarketSkill(
    val id: String,
    /** Install key == target directory name under the global skills root. */
    val enName: String,
    /** Display name (avatar hash source). */
    val name: String,
    val description: String,
    /** Marketplace latest version (`latestVersion`, falling back to `version`). */
    val latestVersion: String?,
    val download: Long,
    val tags: List<String>,
)

/** One merged page of the catalog; the multi-tag merge is hidden from the UI. */
data class MarketPage(val skills: List<MarketSkill>, val hasMore: Boolean)

/** Filter chips of the market tab (single-select). */
enum class MarketTagFilter { ALL, HMOS, DEVECO, UPDATABLE }

/** Catalog query (bundle of params so call sites stay within the 5-param rule). */
data class MarketQuery(val keyword: String, val filter: MarketTagFilter, val pageNum: Int)

/** Zip checksum from the Checksum API. */
data class MarketChecksum(val enName: String, val sha256: String, val size: Long)

/** Registration-table entry persisted by [SkillMarketStateService]. */
data class InstalledSkillRecord(val enName: String, val version: String, val sha256: String, val installedAt: String)

/**
 * Pending package metadata (the sidecar json next to the cached zip); the zip
 * carries no version, and [skillsRoot] feeds the pre-spawn silent apply.
 */
data class PendingMeta(
    val enName: String,
    val version: String,
    val sha256: String,
    val size: Long,
    val skillsRoot: String,
    val downloadedAt: String,
)

/** Derived three-state used by the card and detail buttons (UI view model). */
enum class SkillMarketStatus { INSTALLABLE, UPDATABLE, INSTALLED }

/** The operation currently in flight for a busy skill (drives the busy button labels). */
enum class MarketBusyOp { INSTALL, UPDATE, DELETE }

/** UI view model for one market list row; `busyOp` is EDT-confined. */
data class MarketSkillItem(val skill: MarketSkill, val status: SkillMarketStatus, val busyOp: MarketBusyOp? = null) {
    /** True while any install/update/delete is in flight for this skill. */
    val busy: Boolean get() = busyOp != null
}

/** Result of install/update/remove, mapped to i18n text by the caller. */
sealed interface SkillOpResult {
    data class Success(val enName: String, val version: String?, val skillDir: String?) : SkillOpResult

    data class Failure(val enName: String, val kind: SkillOpError, val message: String) : SkillOpResult
}

enum class SkillOpError {
    NETWORK,
    VERIFY_FAILED,
    NAME_MISMATCH,
    INVALID_PACKAGE,
    NOT_CONNECTED,
    DUPLICATE_UNMANAGED,
    BUILTIN_CONFLICT,
    IO,
    DELETE_FAILED,
    IN_PROGRESS,

    /** The pending package was deliberately not installed (guard rejected) and was removed. */
    SKIPPED,
}

/** Marketplace endpoints, limits, and the detail-page URL template (pixel constants live with the panels). */
object SkillMarketConfig {
    const val BASE_URL = "https://matrix.openharmony.cn"
    const val SUCCESS_CODE = "20000"
    const val PAGE_SIZE = 20
    const val MAX_PAGES_PER_TAG = 10
    const val SEARCH_DEBOUNCE_MS = 300
    const val KEYWORD_MAX_LEN = 100
    const val CONNECT_TIMEOUT_S = 10L
    const val API_TIMEOUT_S = 20L
    const val DOWNLOAD_TIMEOUT_S = 120L

    /** Whole-operation budget; past it the UI is released and the user told to retry. */
    const val OP_TIMEOUT_S = 240L

    /** Auto-update single-package cap; bigger packages keep the manual install path only. */
    const val AUTO_DOWNLOAD_MAX_BYTES = 50L * 1024 * 1024

    /** Minimum interval between background update checks (throttle, last-check.json). */
    const val CHECK_THROTTLE_MS = 12L * 60 * 60 * 1000

    /** Pre-spawn apply budget: no NEW package starts past it (an in-flight one finishes). */
    const val APPLY_BUDGET_MS = 2000L
    val TARGET_TAG_NAMES = setOf("HMOS", "DevEco")
    private const val DETAIL_PAGE_URL_TEMPLATE = "https://matrix.openharmony.cn/#/skillSquare/details?id=%s"

    /** "More details" link; a blank id yields null so the UI hides the row. */
    fun detailPageUrl(id: String): String? = id.takeIf { it.isNotBlank() }?.let { DETAIL_PAGE_URL_TEMPLATE.format(it) }
}

/** Installed-skill handle returned by the installer. */
data class InstalledSkill(val enName: String, val version: String, val skillDir: Path)
