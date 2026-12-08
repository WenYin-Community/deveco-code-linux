package org.deveco.code.session.ui.messages

import org.deveco.code.session.model.isMarkdownClosingFence
import org.deveco.code.session.model.parseMarkdownFenceOpening

private val LINE_SUFFIX = Regex("""^(.+?)(:\d+(?::\d+)?|#L?\d+(?:-L?\d+)?)$""", RegexOption.IGNORE_CASE)
private val WINDOWS_DRIVE = Regex("""^[A-Za-z]:[\\/].*""")
private val UNSAFE_PATH_CHARACTERS = Regex("""[\s<>()\[\]{}"'`|*?#]""")
private val FILE_EXTENSION = Regex("""\.[A-Za-z0-9]{1,12}$""")

/**
 * Turns inline code that unambiguously points at a local file into a Markdown
 * link. The link keeps the original code styling while routing clicks through
 * the same local-file opener as regular Markdown links.
 */
internal fun linkifyFileReferences(markdown: String): String {
    if (!markdown.contains('`')) return markdown

    var fence: String? = null
    return markdown.lineSequence().joinToString("\n") { line ->
        val activeFence = fence
        if (activeFence != null) {
            if (isMarkdownClosingFence(line, activeFence)) fence = null
            return@joinToString line
        }

        parseMarkdownFenceOpening(line)?.let { opening ->
            fence = opening.fence
            return@joinToString line
        }

        if (line.isIndentedCode()) line else linkifyLine(line)
    }
}

private fun String.isIndentedCode(): Boolean = startsWith('\t') || takeWhile { it == ' ' }.length >= 4

private fun linkifyLine(line: String): String {
    val output = StringBuilder(line.length)
    var bracketDepth = 0
    var index = 0

    while (index < line.length) {
        val char = line[index]
        if (char == '\\' && index + 1 < line.length) {
            output.append(line, index, index + 2)
            index += 2
            continue
        }
        if (char == '[') {
            bracketDepth++
            output.append(char)
            index++
            continue
        }
        if (char == ']') {
            if (bracketDepth > 0) bracketDepth--
            output.append(char)
            index++
            continue
        }
        if (char != '`') {
            output.append(char)
            index++
            continue
        }

        val openingLength = line.substring(index).takeWhile { it == '`' }.length
        val contentStart = index + openingLength
        val closingStart = findClosingBackticks(line, contentStart, openingLength)
        if (closingStart < 0) {
            output.append(line, index, contentStart)
            index = contentStart
            continue
        }

        val content = line.substring(contentStart, closingStart)
        val target = content.trim()
        if (bracketDepth == 0 && isLocalFileReference(target)) {
            output
                .append('[')
                .append('`')
                .append(content)
                .append('`')
                .append("](<")
                .append(markdownLinkTarget(target))
                .append(">)")
        } else {
            output.append(line, index, closingStart + openingLength)
        }
        index = closingStart + openingLength
    }

    return output.toString()
}

private fun findClosingBackticks(line: String, start: Int, length: Int): Int {
    var index = start
    while (index < line.length) {
        if (line[index] != '`') {
            index++
            continue
        }
        val runLength = line.substring(index).takeWhile { it == '`' }.length
        if (runLength == length) return index
        index += runLength
    }
    return -1
}

private fun isLocalFileReference(value: String): Boolean {
    if (value.isEmpty() || value.contains("://")) return false

    val suffix = LINE_SUFFIX.matchEntire(value)
    val path = suffix?.groupValues?.get(1) ?: value
    if (path.isEmpty() || UNSAFE_PATH_CHARACTERS.containsMatchIn(path)) return false
    if (path.contains(':') && !WINDOWS_DRIVE.matches(path)) return false
    if (!path.contains('/') && !path.contains('\\') && suffix == null) return false

    val fileName = path.substringAfterLast('/').substringAfterLast('\\')
    return fileName.isNotBlank() &&
        !fileName.startsWith('.') &&
        FILE_EXTENSION.containsMatchIn(fileName)
}

private fun markdownLinkTarget(value: String): String = value.replace("%", "%25").replace("\\", "%5C")
