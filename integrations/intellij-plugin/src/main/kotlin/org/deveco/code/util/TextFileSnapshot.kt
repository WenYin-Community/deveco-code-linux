package org.deveco.code.util

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal const val MAX_TEXT_FILE_BYTES = 2_000_000L

/**
 * Strict UTF-8 snapshot shared by edit tracking and turn-file write-back.
 * Missing and readable text are distinct from files that exist but cannot be
 * written back as text (binary/oversized) and from files the caller must not
 * touch at all (directory/symlink/unreadable).
 */
internal sealed interface TextFileSnapshot {
    data object Missing : TextFileSnapshot
    data class Text(val value: String) : TextFileSnapshot
    data object BinaryOrOversized : TextFileSnapshot
    data object Unreadable : TextFileSnapshot
}

internal fun readTextFileSnapshot(path: Path?): TextFileSnapshot {
    if (path == null) return TextFileSnapshot.Unreadable
    return runCatching {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return TextFileSnapshot.Missing
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) return TextFileSnapshot.Unreadable
        if (Files.size(path) > MAX_TEXT_FILE_BYTES) return TextFileSnapshot.BinaryOrOversized
        readTextFileSnapshot(Files.readAllBytes(path))
    }.getOrDefault(TextFileSnapshot.Unreadable)
}

internal fun readTextFileSnapshot(bytes: ByteArray): TextFileSnapshot {
    if (bytes.size > MAX_TEXT_FILE_BYTES) return TextFileSnapshot.BinaryOrOversized
    if (bytes.any { it == 0.toByte() }) return TextFileSnapshot.BinaryOrOversized
    return runCatching {
        val text = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
        TextFileSnapshot.Text(text)
    }.getOrDefault(TextFileSnapshot.BinaryOrOversized)
}
