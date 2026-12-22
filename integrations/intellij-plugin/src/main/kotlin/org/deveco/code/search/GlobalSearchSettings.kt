package org.deveco.code.search

import org.deveco.code.MyMessageBundle

internal enum class GlobalSearchSettingIcon {
    GENERAL,
    MODEL,
    MCP,
    SKILL,
    ARCHIVE,
}

internal data class GlobalSearchSettingHit(
    val id: String,
    val icon: GlobalSearchSettingIcon,
    val title: String,
    val description: String,
    val filter: String?,
    private val pageTitle: String?,
    private val keywords: String,
    val order: Int,
) {
    fun score(terms: List<String>): Int {
        if (terms.isEmpty()) return 0
        val titleText = title.lowercase()
        val descriptionText = description.lowercase()
        val pageText = pageTitle?.lowercase().orEmpty()
        val keywordText = keywords.lowercase()
        val haystack = "$titleText\n$descriptionText\n$pageText\n$keywordText"
        if (!terms.all(haystack::contains)) return -1
        return terms.sumOf { term ->
            when {
                titleText == term -> 120
                titleText.startsWith(term) -> 80
                titleText.contains(term) -> 55
                pageText.contains(term) -> 30
                descriptionText.contains(term) -> 20
                else -> 8
            }
        }
    }
}

private data class SearchSettingDescriptor(
    val id: String,
    val icon: GlobalSearchSettingIcon,
    val titleKey: String,
    val descriptionKey: String,
    val keywordsKey: String,
    val order: Int,
    val isPage: Boolean = false,
    val pageTitleKey: String? = null,
)

private val settingsCatalog = listOf(
    SearchSettingDescriptor(
        id = "ai.coding.general",
        icon = GlobalSearchSettingIcon.GENERAL,
        titleKey = "settings.general.displayName",
        descriptionKey = "search.global.settings.general.description",
        keywordsKey = "search.global.settings.general.keywords",
        order = 0,
        isPage = true,
    ),
    SearchSettingDescriptor(
        id = "ai.coding.models",
        icon = GlobalSearchSettingIcon.MODEL,
        titleKey = "settings.models.displayName",
        descriptionKey = "search.global.settings.models.description",
        keywordsKey = "search.global.settings.models.keywords",
        order = 1,
        isPage = true,
    ),
    SearchSettingDescriptor(
        id = "ai.coding.mcp",
        icon = GlobalSearchSettingIcon.MCP,
        titleKey = "settings.mcp.displayName",
        descriptionKey = "search.global.settings.mcp.description",
        keywordsKey = "search.global.settings.mcp.keywords",
        order = 2,
        isPage = true,
    ),
    SearchSettingDescriptor(
        id = "ai.coding.skill",
        icon = GlobalSearchSettingIcon.SKILL,
        titleKey = "settings.skill.displayName",
        descriptionKey = "search.global.settings.skill.description",
        keywordsKey = "search.global.settings.skill.keywords",
        order = 3,
        isPage = true,
    ),
    SearchSettingDescriptor(
        id = "ai.coding.archived",
        icon = GlobalSearchSettingIcon.ARCHIVE,
        titleKey = "settings.archived.displayName",
        descriptionKey = "search.global.settings.archived.description",
        keywordsKey = "search.global.settings.archived.keywords",
        order = 4,
        isPage = true,
    ),
    SearchSettingDescriptor(
        id = "ai.coding.general",
        icon = GlobalSearchSettingIcon.GENERAL,
        titleKey = "settings.runningPrompt.title",
        descriptionKey = "settings.runningPrompt.description",
        keywordsKey = "search.global.settings.runningPrompt.keywords",
        order = 10,
        pageTitleKey = "settings.general.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.general",
        icon = GlobalSearchSettingIcon.GENERAL,
        titleKey = "settings.suggestions.title",
        descriptionKey = "settings.suggestions.description",
        keywordsKey = "search.global.settings.suggestions.keywords",
        order = 11,
        pageTitleKey = "settings.general.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.general",
        icon = GlobalSearchSettingIcon.GENERAL,
        titleKey = "settings.privacy.stats.title",
        descriptionKey = "settings.privacy.stats.description",
        keywordsKey = "search.global.settings.stats.keywords",
        order = 11,
        pageTitleKey = "settings.general.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.general",
        icon = GlobalSearchSettingIcon.GENERAL,
        titleKey = "settings.privacy.improvement.title",
        descriptionKey = "settings.privacy.improvement.description",
        keywordsKey = "search.global.settings.improvement.keywords",
        order = 12,
        pageTitleKey = "settings.general.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.general",
        icon = GlobalSearchSettingIcon.GENERAL,
        titleKey = "settings.attention.mode.title",
        descriptionKey = "settings.attention.mode.description",
        keywordsKey = "search.global.settings.notifications.keywords",
        order = 13,
        pageTitleKey = "settings.general.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.models",
        icon = GlobalSearchSettingIcon.MODEL,
        titleKey = "search.global.settings.apiKey.title",
        descriptionKey = "search.global.settings.apiKey.description",
        keywordsKey = "search.global.settings.apiKey.keywords",
        order = 20,
        pageTitleKey = "settings.models.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.models",
        icon = GlobalSearchSettingIcon.MODEL,
        titleKey = "settings.models.add",
        descriptionKey = "search.global.settings.addModel.description",
        keywordsKey = "search.global.settings.addModel.keywords",
        order = 21,
        pageTitleKey = "settings.models.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.models",
        icon = GlobalSearchSettingIcon.MODEL,
        titleKey = "settings.models.openConfig",
        descriptionKey = "search.global.settings.openConfig.description",
        keywordsKey = "search.global.settings.openConfig.keywords",
        order = 22,
        pageTitleKey = "settings.models.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.mcp",
        icon = GlobalSearchSettingIcon.MCP,
        titleKey = "search.global.settings.mcpServers.title",
        descriptionKey = "search.global.settings.mcpServers.description",
        keywordsKey = "search.global.settings.mcpServers.keywords",
        order = 30,
        pageTitleKey = "settings.mcp.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.mcp",
        icon = GlobalSearchSettingIcon.MCP,
        titleKey = "settings.mcp.panel.toolsTitle",
        descriptionKey = "search.global.settings.mcpTools.description",
        keywordsKey = "search.global.settings.mcpTools.keywords",
        order = 31,
        pageTitleKey = "settings.mcp.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.mcp",
        icon = GlobalSearchSettingIcon.MCP,
        titleKey = "settings.mcp.auth.title",
        descriptionKey = "search.global.settings.mcpAuth.description",
        keywordsKey = "search.global.settings.mcpAuth.keywords",
        order = 32,
        pageTitleKey = "settings.mcp.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.skill",
        icon = GlobalSearchSettingIcon.SKILL,
        titleKey = "skill.section.global",
        descriptionKey = "skill.description.global",
        keywordsKey = "search.global.settings.skillGlobal.keywords",
        order = 40,
        pageTitleKey = "settings.skill.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.skill",
        icon = GlobalSearchSettingIcon.SKILL,
        titleKey = "skill.section.project",
        descriptionKey = "skill.description.project",
        keywordsKey = "search.global.settings.skillProject.keywords",
        order = 41,
        pageTitleKey = "settings.skill.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.skill",
        icon = GlobalSearchSettingIcon.SKILL,
        titleKey = "skill.section.builtin",
        descriptionKey = "skill.description.builtin",
        keywordsKey = "search.global.settings.skillBuiltin.keywords",
        order = 42,
        pageTitleKey = "settings.skill.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.skill",
        icon = GlobalSearchSettingIcon.SKILL,
        titleKey = "skill.tooltip.import",
        descriptionKey = "search.global.settings.skillImport.description",
        keywordsKey = "search.global.settings.skillImport.keywords",
        order = 43,
        pageTitleKey = "settings.skill.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.archived",
        icon = GlobalSearchSettingIcon.ARCHIVE,
        titleKey = "search.global.settings.archivedRestore.title",
        descriptionKey = "search.global.settings.archivedRestore.description",
        keywordsKey = "search.global.settings.archivedRestore.keywords",
        order = 50,
        pageTitleKey = "settings.archived.displayName",
    ),
    SearchSettingDescriptor(
        id = "ai.coding.archived",
        icon = GlobalSearchSettingIcon.ARCHIVE,
        titleKey = "search.global.settings.archivedDelete.title",
        descriptionKey = "search.global.settings.archivedDelete.description",
        keywordsKey = "search.global.settings.archivedDelete.keywords",
        order = 51,
        pageTitleKey = "settings.archived.displayName",
    ),
)

internal fun searchSettings(query: String): List<GlobalSearchSettingHit> {
    val terms = query.trim().lowercase().split(Regex("\\s+")).filter(String::isNotEmpty)
    if (terms.isEmpty()) {
        return settingsCatalog.filter { it.isPage }.map { it.toHit() }
    }
    return settingsCatalog
        .map { it.toHit() }
        .mapNotNull { hit -> hit.score(terms).takeIf { it >= 0 }?.let { hit to it } }
        .sortedWith(
            compareByDescending<Pair<GlobalSearchSettingHit, Int>> { it.second }
                .thenBy { it.first.order },
        )
        .map { it.first }
}

private fun SearchSettingDescriptor.toHit(): GlobalSearchSettingHit {
    val title = MyMessageBundle.message(titleKey)
    val pageTitle = pageTitleKey?.let(MyMessageBundle::message)
    val description = MyMessageBundle.message(descriptionKey)
    return GlobalSearchSettingHit(
        id = id,
        icon = icon,
        title = title,
        description = if (pageTitle == null) description else "$pageTitle · $description",
        filter = if (isPage) null else pageTitle,
        pageTitle = pageTitle,
        keywords = MyMessageBundle.message(keywordsKey),
        order = order,
    )
}
