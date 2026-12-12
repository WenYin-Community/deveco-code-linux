package org.deveco.code.search

import com.intellij.openapi.project.Project
import org.deveco.code.session.ui.composer.MentionKind
import org.deveco.code.session.ui.composer.searchProjectFiles

internal fun searchWorkspaceFiles(project: Project, query: String, limit: Int): List<GlobalSearchFileHit> {
    val trimmed = query.trim()
    val nameQuery = trimmed.substringAfterLast('/').substringAfterLast('\\')
    if (nameQuery.isEmpty()) return emptyList()
    val pathQuery = trimmed.replace('\\', '/')
    val matchPath = pathQuery.contains('/')
    return searchProjectFiles(nameQuery, project, limit * 3)
        .asSequence()
        .filter { it.kind == MentionKind.FILE }
        .filter { !matchPath || it.relativePath.contains(pathQuery, ignoreCase = true) }
        .map { GlobalSearchFileHit(it.name, it.path, it.relativePath) }
        .distinctBy { it.path }
        .take(limit)
        .toList()
}
