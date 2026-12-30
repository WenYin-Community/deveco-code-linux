package org.deveco.code.util

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal const val MAX_TEXT_FILE_BYTES = 2_000_000L

/**
 * Strict text snapshot shared by edit tracking and turn-file write-back.
 * Missing and readable text are distinct from files that exist but cannot be
 * written back as text (binary/oversized) and from files the caller must not
 * touch at all (directory/symlink/unreadable). Text is UTF-8, or UTF-16 when
 * the bytes start with a UTF-16 BOM (Windows PowerShell redirection output).
 * The snapshot only feeds display and eligibility; byte fidelity is kept by
 * the ledger versions, never by re-encoding this text.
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
    if (isUtf16BomText(bytes)) return decodeUtf16Text(bytes)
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

private fun isUtf16BomText(bytes: ByteArray): Boolean {
    if (bytes.size < 2 || (bytes.size - 2) % 2 != 0) return false
    val first = bytes[0].toInt() and 0xFF
    val second = bytes[1].toInt() and 0xFF
    if (first == 0xFF && second == 0xFE) {
        val looksLikeUtf32 = bytes.size >= 4 && bytes[2].toInt() == 0 && bytes[3].toInt() == 0
        return !looksLikeUtf32
    }
    return first == 0xFE && second == 0xFF
}

private fun decodeUtf16Text(bytes: ByteArray): TextFileSnapshot = runCatching {
    val littleEndian = (bytes[0].toInt() and 0xFF) == 0xFF
    val charset = if (littleEndian) StandardCharsets.UTF_16LE else StandardCharsets.UTF_16BE
    val text = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, 2, bytes.size - 2))
        .toString()
    if (text.indexOf('\u0000') >= 0) TextFileSnapshot.BinaryOrOversized else TextFileSnapshot.Text(text)
}.getOrDefault(TextFileSnapshot.BinaryOrOversized)
