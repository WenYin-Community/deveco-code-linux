package org.deveco.code.session.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import org.deveco.code.action.ProfilerJump
import org.deveco.code.session.model.ProfilerJumpLink
import org.deveco.code.session.model.decodeLocalLinkPath
import org.deveco.code.session.model.isWindowsPath
import org.deveco.code.session.model.linkScheme
import org.deveco.code.session.model.parseColonLocationSuffix
import org.deveco.code.session.model.parseFileUri
import org.deveco.code.session.model.parseHashLocationSuffix
import org.deveco.code.util.resolveVirtualFileWithRefresh
import org.deveco.code.util.runInEdt
import java.nio.file.Path

internal sealed interface MarkdownLinkTarget {
    data class External(val url: String) : MarkdownLinkTarget
    data class LocalFile(val path: String, val line: Int, val endLine: Int = line, val column: Int? = null) :
        MarkdownLinkTarget

    data class IdeAction(val raw: String) : MarkdownLinkTarget
    data object Ignore : MarkdownLinkTarget
}

private data class LocalLinkPath(val path: String, val line: Int, val endLine: Int, val column: Int? = null)

private val SAFE_EXTERNAL_SCHEMES = setOf("http", "https", "mailto")

internal fun resolveMarkdownLink(url: String, basePath: String?): MarkdownLinkTarget {
    val value = url.trim().removeSurrounding("<", ">")
    if (value.isEmpty() || value.startsWith('#') || value.startsWith('?')) return MarkdownLinkTarget.Ignore

    if (!isWindowsPath(value)) {
        val scheme = linkScheme(value)?.lowercase()
        if (scheme != null) {
            if (scheme in SAFE_EXTERNAL_SCHEMES) return MarkdownLinkTarget.External(value)
            if (scheme == "file") return resolveFileUri(value, basePath)
            if (ProfilerJumpLink.parse(value) != null) return MarkdownLinkTarget.IdeAction(value)
            return MarkdownLinkTarget.Ignore
        }
    }
    if (ProfilerJumpLink.parse(value) != null) return MarkdownLinkTarget.IdeAction(value)

    return resolveLocalLink(value, basePath)
}

internal fun openMarkdownLink(project: Project, url: String, openExternal: ((String) -> Unit)? = null) {
    when (val target = resolveMarkdownLink(url, project.basePath)) {
        is MarkdownLinkTarget.External -> openExternal?.invoke(target.url) ?: BrowserUtil.browse(target.url)

        is MarkdownLinkTarget.LocalFile -> openMarkdownFile(
            project,
            target.path,
            target.line,
            target.endLine,
            target.column,
        )

        is MarkdownLinkTarget.IdeAction -> ProfilerJump.open(project, target.raw)

        MarkdownLinkTarget.Ignore -> Unit
    }
}

private fun resolveFileUri(value: String, basePath: String?): MarkdownLinkTarget {
    val parts = parseFileUri(value)
        ?: return resolveLocalLink(value.removePrefix("file:"), basePath)
    val line = parts.line ?: 1
    return resolveLocalPath(
        parts.path,
        basePath,
        line,
        parts.endLine ?: line,
        percentDecode = false,
        column = parts.column,
    )
}

private fun resolveLocalLink(value: String, basePath: String?): MarkdownLinkTarget {
    val local = splitLocalLine(value)
    if (local.path.isBlank()) return MarkdownLinkTarget.Ignore
    return resolveLocalPath(
        local.path,
        basePath,
        local.line,
        local.endLine,
        percentDecode = true,
        column = local.column,
    )
}

private fun splitLocalLine(value: String): LocalLinkPath {
    parseHashLocationSuffix(value, requireL = false)?.let {
        val line = it.line?.takeIf { line -> line > 0 } ?: 1
        val column = it.column?.takeIf { column -> column > 0 }
        val endLine = it.endLine?.takeIf { end -> end >= line } ?: line
        return LocalLinkPath(it.path, line, endLine, column)
    }
    parseColonLocationSuffix(value)?.let {
        val line = it.line?.takeIf { line -> line > 0 } ?: 1
        val column = it.column?.takeIf { column -> column > 0 }
        return LocalLinkPath(it.path, line, line, column)
    }
    return LocalLinkPath(value.substringBefore('#').substringBefore('?'), 1, 1)
}

private fun resolveLocalPath(
    value: String,
    basePath: String?,
    line: Int,
    endLine: Int,
    percentDecode: Boolean,
    column: Int? = null,
): MarkdownLinkTarget {
    val decoded = if (percentDecode) decodeLocalLinkPath(value.trim()) else value.trim()
    val pathText = expandHome(decoded)
    if (pathText.isBlank()) return MarkdownLinkTarget.Ignore
    val path = runCatching { Path.of(pathText) }.getOrNull() ?: return MarkdownLinkTarget.Ignore
    val resolved = if (path.isAbsolute) {
        path
    } else {
        val base = basePath?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Path.of(it) }.getOrNull() }
            ?: return MarkdownLinkTarget.Ignore
        base.resolve(path)
    }.normalize()
    return MarkdownLinkTarget.LocalFile(resolved.toString(), line, endLine, column)
}

private fun expandHome(value: String): String {
    if (value == "~") return System.getProperty("user.home")
    if (!value.startsWith("~/")) return value
    return System.getProperty("user.home") + value.drop(1)
}

private fun openMarkdownFile(project: Project, path: String, line: Int, endLine: Int, column: Int?) {
    ApplicationManager.getApplication().executeOnPooledThread {
        val virtualFile = project.resolveVirtualFileWithRefresh(path) ?: return@executeOnPooledThread
        project.runInEdt {
            val editor = FileEditorManager.getInstance(project).openTextEditor(
                OpenFileDescriptor(
                    project,
                    virtualFile,
                    (line - 1).coerceAtLeast(0),
                    ((column ?: 1) - 1).coerceAtLeast(0),
                ),
                true,
            ) ?: return@runInEdt
            if (endLine <= line) return@runInEdt

            val document = editor.document
            val lastLine = (document.lineCount - 1).coerceAtLeast(0)
            val startLine = (line - 1).coerceIn(0, lastLine)
            val lastSelectedLine = (endLine - 1).coerceIn(startLine, lastLine)
            editor.selectionModel.setSelection(
                document.getLineStartOffset(startLine),
                document.getLineEndOffset(lastSelectedLine),
            )
        }
    }
}
