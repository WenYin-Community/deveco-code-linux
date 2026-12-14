package org.deveco.code.session.ui.markdown

/**
 * RFC 3492 port of punycode.js's domain/email mapping used by markdown-it.
 * Java's IDN implementation is stricter than punycode.js and rejects labels
 * that markdown-it encodes, so URL normalization cannot delegate to IDN.
 */
internal object MarkdownPunycode {
    fun toAscii(value: String): String = mapDomain(value) { label ->
        if (label.any { it.code > 0x7F }) "xn--${encode(label)}" else label
    }

    fun toUnicode(value: String): String = mapDomain(value) { label ->
        if (label.startsWith("xn--")) decode(label.substring(4).lowercase()) else label
    }

    private fun mapDomain(value: String, transform: (String) -> String): String {
        val parts = value.split('@')
        val prefix = if (parts.size > 1) "${parts[0]}@" else ""
        val domain = if (parts.size > 1) parts[1] else value
        return prefix + domain
            .replace('\u3002', '.')
            .replace('\uFF0E', '.')
            .replace('\uFF61', '.')
            .split('.')
            .joinToString(".") { transform(it) }
    }

    private fun encode(value: String): String {
        val input = value.toCodePointArray()
        val output = StringBuilder()
        input.filter { it < INITIAL_N }.forEach { output.append(it.toChar()) }
        val basicLength = output.length
        var handled = basicLength
        if (basicLength > 0) output.append(DELIMITER)

        var n = INITIAL_N
        var delta = 0L
        var bias = INITIAL_BIAS
        while (handled < input.size) {
            val m = input.filter { it >= n }.minOrNull() ?: break
            delta += (m - n).toLong() * (handled + 1)
            n = m
            input.forEach { codePoint ->
                if (codePoint < n) delta++
                if (codePoint != n) return@forEach

                var q = delta
                var k = BASE
                while (true) {
                    val threshold = threshold(k, bias)
                    if (q < threshold) break
                    val baseMinusT = BASE - threshold
                    output.append(digitToBasic((threshold + (q - threshold) % baseMinusT).toInt()))
                    q = (q - threshold) / baseMinusT
                    k += BASE
                }
                output.append(digitToBasic(q.toInt()))
                bias = adapt(delta, handled + 1, handled == basicLength)
                delta = 0
                handled++
            }
            delta++
            n++
        }
        return output.toString()
    }

    private fun decode(value: String): String {
        val output = mutableListOf<Int>()
        val basic = value.lastIndexOf(DELIMITER).coerceAtLeast(0)
        for (index in 0 until basic) output.add(value[index].code)

        var index = if (basic > 0) basic + 1 else 0
        var n = INITIAL_N
        var i = 0L
        var bias = INITIAL_BIAS
        while (index < value.length) {
            val oldI = i
            var weight = 1L
            var k = BASE
            while (true) {
                require(index < value.length) { "Invalid punycode input" }
                val digit = basicToDigit(value[index++])
                require(digit < BASE) { "Invalid punycode input" }
                i += digit * weight
                val threshold = threshold(k, bias)
                if (digit < threshold) break
                weight *= BASE - threshold
                k += BASE
            }
            val outputLength = output.size + 1
            bias = adapt(i - oldI, outputLength, oldI == 0L)
            n += (i / outputLength).toInt()
            i %= outputLength
            output.add(i.toInt(), n)
            i++
        }

        return buildString {
            output.forEach { codePoint ->
                if (codePoint <= 0xFFFF) append(codePoint.toChar()) else appendCodePoint(codePoint)
            }
        }
    }

    private fun threshold(k: Int, bias: Int): Int = when {
        k <= bias -> T_MIN
        k >= bias + T_MAX -> T_MAX
        else -> k - bias
    }

    private fun adapt(delta: Long, numPoints: Int, firstTime: Boolean): Int {
        var value = if (firstTime) delta / DAMP else delta shr 1
        value += value / numPoints
        var k = 0
        while (value > (BASE - T_MIN) * T_MAX / 2) {
            value /= BASE - T_MIN
            k += BASE
        }
        return (k + (BASE - T_MIN + 1) * value / (value + SKEW)).toInt()
    }

    private fun digitToBasic(digit: Int): Char {
        val code = digit + 22 + if (digit < 26) 75 else 0
        return code.toChar()
    }

    private fun basicToDigit(code: Char): Int = when (code) {
        in '0'..'9' -> 26 + (code - '0')
        in 'A'..'Z' -> code - 'A'
        in 'a'..'z' -> code - 'a'
        else -> BASE
    }

    private fun String.toCodePointArray(): IntArray {
        val result = mutableListOf<Int>()
        var index = 0
        while (index < length) {
            val first = this[index++].code
            if (first in 0xD800..0xDBFF && index < length) {
                val second = this[index].code
                if (second in 0xDC00..0xDFFF) {
                    index++
                    result.add(((first and 0x3FF) shl 10) + (second and 0x3FF) + 0x10000)
                    continue
                }
            }
            result.add(first)
        }
        return result.toIntArray()
    }

    private const val BASE = 36
    private const val T_MIN = 1
    private const val T_MAX = 26
    private const val SKEW = 38
    private const val DAMP = 700
    private const val INITIAL_BIAS = 72
    private const val INITIAL_N = 128
    private const val DELIMITER = '-'
}
