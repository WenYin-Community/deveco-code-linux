package org.deveco.code.session.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import org.deveco.code.util.resolveVirtualFileWithRefresh
import org.deveco.code.util.runInEdt
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path

internal sealed interface MarkdownLinkTarget {
    data class External(val url: String) : MarkdownLinkTarget
    data class LocalFile(val path: String, val line: Int, val endLine: Int = line) : MarkdownLinkTarget
    data object Ignore : MarkdownLinkTarget
}

private data class LocalLinkPath(val path: String, val line: Int, val endLine: Int)

private val SCHEME_PATTERN = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
private val WINDOWS_DRIVE_PATTERN = Regex("^[A-Za-z]:[\\\\/].*")
private val HASH_LINE_PATTERN = Regex("""^(.+?)#L?(\d+)(?:-L?(\d+))?$""", RegexOption.IGNORE_CASE)
private val COLON_LINE_PATTERN = Regex("""^(.+?):(\d+)(?::\d+)?$""")
private val FRAGMENT_LINE_PATTERN = Regex("""^L?(\d+)(?:-L?(\d+))?$""", RegexOption.IGNORE_CASE)
private val SAFE_EXTERNAL_SCHEMES = setOf("http", "https", "mailto")

internal fun resolveMarkdownLink(url: String, basePath: String?): MarkdownLinkTarget {
    val value = url.trim().removeSurrounding("<", ">")
    if (value.isEmpty() || value.startsWith('#') || value.startsWith('?')) return MarkdownLinkTarget.Ignore

    if (!WINDOWS_DRIVE_PATTERN.matches(value)) {
        val scheme = SCHEME_PATTERN.find(value)?.groupValues?.get(1)?.lowercase()
        if (scheme != null) {
            if (scheme in SAFE_EXTERNAL_SCHEMES) return MarkdownLinkTarget.External(value)
            if (scheme == "file") return resolveFileUri(value, basePath)
            return MarkdownLinkTarget.Ignore
        }
    }

    return resolveLocalLink(value, basePath)
}

internal fun openMarkdownLink(project: Project, url: String, openExternal: ((String) -> Unit)? = null) {
    when (val target = resolveMarkdownLink(url, project.basePath)) {
        is MarkdownLinkTarget.External -> openExternal?.invoke(target.url) ?: BrowserUtil.browse(target.url)
        is MarkdownLinkTarget.LocalFile -> openMarkdownFile(project, target.path, target.line, target.endLine)
        MarkdownLinkTarget.Ignore -> Unit
    }
}

private fun resolveFileUri(value: String, basePath: String?): MarkdownLinkTarget {
    val uri = runCatching { URI(value) }.getOrNull()
        ?: return resolveLocalLink(value.removePrefix("file:"), basePath)
    val host = uri.host?.takeIf { it.isNotBlank() && !it.equals("localhost", ignoreCase = true) }
    val rawPath = uri.path?.takeIf { it.isNotBlank() }
        ?: uri.schemeSpecificPart.substringBefore('?').substringBefore('#').takeIf { it.isNotBlank() }
        ?: return MarkdownLinkTarget.Ignore
    val path = when {
        host != null -> "//$host$rawPath"
        WINDOWS_DRIVE_PATTERN.matches(rawPath.removePrefix("/")) -> rawPath.removePrefix("/")
        else -> rawPath
    }
    val (line, endLine) = fragmentLineRange(uri.fragment)
    return resolveLocalPath(path, basePath, line, endLine, percentDecode = false)
}

private fun resolveLocalLink(value: String, basePath: String?): MarkdownLinkTarget {
    val local = splitLocalLine(value)
    if (local.path.isBlank()) return MarkdownLinkTarget.Ignore
    return resolveLocalPath(local.path, basePath, local.line, local.endLine, percentDecode = true)
}

private fun splitLocalLine(value: String): LocalLinkPath {
    HASH_LINE_PATTERN.matchEntire(value)?.let {
        val line = it.groupValues[2].toIntOrNull()?.takeIf { line -> line > 0 } ?: 1
        val endLine = it.groupValues[3].toIntOrNull()?.takeIf { end -> end >= line } ?: line
        return LocalLinkPath(it.groupValues[1], line, endLine)
    }
    COLON_LINE_PATTERN.matchEntire(value)?.let {
        val line = it.groupValues[2].toIntOrNull()?.takeIf { line -> line > 0 } ?: 1
        return LocalLinkPath(it.groupValues[1], line, line)
    }
    return LocalLinkPath(value.substringBefore('#').substringBefore('?'), 1, 1)
}

private fun resolveLocalPath(
    value: String,
    basePath: String?,
    line: Int,
    endLine: Int,
    percentDecode: Boolean,
): MarkdownLinkTarget {
    val decoded = if (percentDecode) decodePercent(value.trim()) else value.trim()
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
    return MarkdownLinkTarget.LocalFile(resolved.toString(), line, endLine)
}

private fun fragmentLineRange(fragment: String?): Pair<Int, Int> {
    val match = fragment?.let { FRAGMENT_LINE_PATTERN.matchEntire(it) } ?: return 1 to 1
    val line = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: 1
    val endLine = match.groupValues[2].toIntOrNull()?.takeIf { it >= line } ?: line
    return line to endLine
}

private fun decodePercent(value: String): String = runCatching {
    URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8)
}.getOrDefault(value)

private fun expandHome(value: String): String {
    if (value == "~") return System.getProperty("user.home")
    if (!value.startsWith("~/")) return value
    return System.getProperty("user.home") + value.drop(1)
}

private fun openMarkdownFile(project: Project, path: String, line: Int, endLine: Int) {
    ApplicationManager.getApplication().executeOnPooledThread {
        val virtualFile = project.resolveVirtualFileWithRefresh(path) ?: return@executeOnPooledThread
        project.runInEdt {
            val editor = FileEditorManager.getInstance(project).openTextEditor(
                OpenFileDescriptor(project, virtualFile, (line - 1).coerceAtLeast(0), 0),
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
