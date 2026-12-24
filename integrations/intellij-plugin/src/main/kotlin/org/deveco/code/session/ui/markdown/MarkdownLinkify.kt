package org.deveco.code.session.ui.markdown

internal class MarkdownLinkifyMatch(val text: String, val schema: String, val index: Int, val lastIndex: Int) {
    val raw: String = text.substring(index, lastIndex)
    var url: String = raw
}

private class LinkifyCandidate(val schema: String, val index: Int, val lastIndex: Int)

internal object MarkdownLinkify {
    fun pretest(text: String): Boolean = LinkifyPatterns.pretest.containsMatchIn(text)

    fun test(text: String): Boolean {
        if (text.isEmpty()) return false
        if (LinkifyPatterns.schemaTest.containsMatchIn(text) &&
            LinkifyPatterns.schemaSearch.findAll(text).any { match ->
                val schema = match.groups[2]?.value ?: return@any false
                testSchemaAt(text, schema, match.range.last + 1) > 0
            }
        ) {
            return true
        }
        if (LinkifyPatterns.hostFuzzyTest.containsMatchIn(text) &&
            LinkifyPatterns.linkNoIpFuzzy.containsMatchIn(text)
        ) {
            return true
        }
        return text.contains('@') && LinkifyPatterns.emailFuzzy.containsMatchIn(text)
    }

    fun matchAtStart(text: String): MarkdownLinkifyMatch? {
        if (text.isEmpty()) return null
        val match = LinkifyPatterns.schemaAtStart.find(text) ?: return null
        val schema = match.groups[2]?.value ?: return null
        val length = testSchemaAt(text, schema, match.range.last + 1)
        if (length == 0) return null
        val result = MarkdownLinkifyMatch(
            text,
            schema,
            match.groups[2]!!.range.first,
            match.range.last + 1 + length,
        )
        normalize(result)
        return result
    }

    fun match(text: String): List<MarkdownLinkifyMatch> {
        if (text.isEmpty()) return emptyList()
        val schemed = mutableListOf<LinkifyCandidate>()
        val fuzzyLinks = mutableListOf<LinkifyCandidate>()
        val fuzzyEmails = mutableListOf<LinkifyCandidate>()

        if (LinkifyPatterns.schemaTest.containsMatchIn(text)) {
            LinkifyPatterns.schemaSearch.findAll(text).forEach { match ->
                val schema = match.groups[2]?.value ?: return@forEach
                val end = match.range.last + 1
                val length = testSchemaAt(text, schema, end)
                if (length > 0) {
                    schemed.add(LinkifyCandidate(schema, match.groups[2]!!.range.first, end + length))
                }
            }
        }

        LinkifyPatterns.linkNoIpFuzzyGlobal.findAll(text).forEach { match ->
            val link = match.groups[2] ?: return@forEach
            if (isLikelyBareFileName(link.value)) return@forEach
            fuzzyLinks.add(LinkifyCandidate("", link.range.first, match.range.last + 1))
        }
        LinkifyPatterns.emailFuzzyGlobal.findAll(text).forEach { match ->
            val email = match.groups[2] ?: return@forEach
            fuzzyEmails.add(LinkifyCandidate("mailto:", email.range.first, match.range.last + 1))
        }

        val indexes = intArrayOf(0, 0, 0)
        val result = mutableListOf<MarkdownLinkifyMatch>()
        var lastIndex = 0
        while (true) {
            val candidates = arrayOf(
                schemed.getOrNull(indexes[0]),
                fuzzyEmails.getOrNull(indexes[1]),
                fuzzyLinks.getOrNull(indexes[2]),
            )
            val candidate = choose(choose(candidates[0], candidates[1]), candidates[2]) ?: break
            when (candidate) {
                candidates[0] -> indexes[0]++
                candidates[1] -> indexes[1]++
                else -> indexes[2]++
            }
            if (candidate.index < lastIndex) continue

            result.add(
                MarkdownLinkifyMatch(text, candidate.schema, candidate.index, candidate.lastIndex).also(::normalize),
            )
            lastIndex = candidate.lastIndex
        }
        return result
    }

    private fun choose(first: LinkifyCandidate?, second: LinkifyCandidate?): LinkifyCandidate? {
        if (first == null) return second
        if (second == null) return first
        if (first.index != second.index) return if (first.index < second.index) first else second
        return if (first.lastIndex >= second.lastIndex) first else second
    }

    private fun testSchemaAt(text: String, schema: String, position: Int): Int = when (schema.lowercase()) {
        "http:", "https:", "ftp:" -> LinkifyPatterns.http.find(text.substring(position))?.value?.length ?: 0

        "//" -> {
            if (position >= 3 && (text[position - 3] == ':' || text[position - 3] == '/')) {
                0
            } else {
                LinkifyPatterns.protocolRelative.find(text.substring(position))?.value?.length ?: 0
            }
        }

        "mailto:" -> LinkifyPatterns.mailto.find(text.substring(position))?.value?.length ?: 0

        else -> 0
    }

    private fun normalize(match: MarkdownLinkifyMatch) {
        if (match.schema.isEmpty()) {
            match.url = "http://${match.url}"
        }
        if (match.schema == "mailto:" && !match.url.startsWith("mailto:", ignoreCase = true)) {
            match.url = "mailto:${match.url}"
        }
    }
}

/**
 * Bare development file names such as `verify-concurrent-d.md` can also match
 * the fuzzy host rule when their extension is a TLD. Keep explicit schemes and
 * `www.` hosts on the URL path; this decision must not depend on the file
 * existing, because a deleted file still remains a file reference.
 */
private fun isLikelyBareFileName(value: String): Boolean {
    if (value.startsWith("www.", ignoreCase = true)) return false
    val host = value.takeWhile { it != '/' && it != '\\' && it != '?' && it != '#' && it != ':' }
    return host.substringAfterLast('.', "").lowercase() in FILE_LIKE_EXTENSIONS
}

private val FILE_LIKE_EXTENSIONS = setOf(
    "md", "markdown", "mdx", "txt", "rst", "adoc", "log", "csv", "tsv",
    "json", "jsonc", "yaml", "yml", "toml", "ini", "conf", "properties", "xml", "env", "lock",
    "kt", "kts", "java", "js", "jsx", "mjs", "cjs", "ts", "tsx", "vue", "svelte",
    "py", "pyi", "rb", "go", "rs", "c", "h", "cc", "cpp", "hpp", "cs", "swift",
    "scala", "groovy", "php", "sql", "graphql", "proto", "css", "scss", "less",
    "ps1", "bat", "cmd", "sh", "bash", "zsh",
    "zip", "tar", "gz", "7z", "pdf", "docx", "xlsx", "pptx", "png", "jpg", "jpeg", "gif", "svg",
    "webp", "jar", "class",
)

private object LinkifyPatterns {
    private const val TEXT_SEPARATORS = "[><\uFF5C]"
    private const val ZPC = "(?:\\p{Z}|\\p{P}|\\p{Cc})"
    private const val ZC = "(?:\\p{Z}|\\p{Cc})"
    private const val ANY = "[\\s\\S]"
    private const val PSEUDO_LETTER = "(?:(?!$TEXT_SEPARATORS|$ZPC)$ANY)"
    private const val IP4 =
        "(?:(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)"
    private const val AUTH = "(?:(?:(?!$ZC|[@/\\[\\]()])$ANY){1,50}@)?"
    private const val PORT =
        "(?::(?:6(?:[0-4]\\d{3}|5(?:[0-4]\\d{2}|5(?:[0-2]\\d|3[0-5])))|[1-5]?\\d{1,4}))?"
    private const val HOST_TERMINATOR =
        "(?=\\z|$TEXT_SEPARATORS|$ZPC)(?!--|_|:\\d|\\.-|\\.(?!\\z|$ZPC))"
    private const val PATH =
        "(?:[/?#](?:" +
            "(?!(?:$ZC)|$TEXT_SEPARATORS|[()\\[\\]{}.,\"'?!\\-;])$ANY|" +
            "\\[(?:(?!$ZC|\\]).)*\\]|" +
            "\\((?:(?!$ZC|[)]).)*\\)|" +
            "\\{(?:(?!$ZC|[}]).)*\\}|" +
            "\"(?:(?!$ZC|[\"]).)+\"|" +
            "'(?:(?!$ZC|[']).)+'|" +
            "'(?=$PSEUDO_LETTER|[-])|" +
            "\\.{2,}[a-zA-Z0-9%/&]|" +
            "\\.(?!$ZC|[.]|\\z)|" +
            "-+|" +
            ",(?!$ZC|\\z)|" +
            ";(?!$ZC|\\z)|" +
            "!+(?!$ZC|[!]|\\z)|" +
            "\\?(?!$ZC|[?]|\\z)" +
            ")+|/)?"
    private const val EMAIL_NAME =
        "[-;:&=+$,\\.a-zA-Z0-9_][-;:&=+$,\"\\.a-zA-Z0-9_]{0,63}"
    private const val XN = "xn--[a-z0-9\\-]{1,59}"
    private const val DOMAIN_ROOT = "(?:$XN|$PSEUDO_LETTER{1,63})"
    private const val DOMAIN =
        "(?:$XN|$PSEUDO_LETTER|$PSEUDO_LETTER(?:-|$PSEUDO_LETTER){0,61}$PSEUDO_LETTER)"
    private const val HOST = "(?:(?:(?:(?:$DOMAIN)\\.)*$DOMAIN))"
    private const val HOST_FUZZY = "(?:$IP4|(?:(?:(?:$DOMAIN)\\.)+(?:%TLDS%)))"
    private const val HOST_NO_IP_FUZZY = "(?:(?:(?:$DOMAIN)\\.)+(?:%TLDS%))"
    private const val HOST_STRICT = "$HOST$HOST_TERMINATOR"
    private const val HOST_FUZZY_STRICT = "$HOST_FUZZY$HOST_TERMINATOR"
    private const val HOST_PORT_STRICT = "$HOST$PORT$HOST_TERMINATOR"
    private const val HOST_PORT_NO_IP_FUZZY_STRICT = "$HOST_NO_IP_FUZZY$PORT$HOST_TERMINATOR"

    private const val TWO_CHAR_TLDS =
        "a[cdefgilmnoqrstuwxz]|b[abdefghijmnorstvwyz]|c[acdfghiklmnoruvwxyz]|d[ejkmoz]|" +
            "e[cegrstu]|f[ijkmor]|g[abdefghilmnpqrstuwy]|h[kmnrtu]|i[delmnoqrst]|j[emop]|" +
            "k[eghimnprwyz]|l[abcikrstuvy]|m[acdeghklmnopqrstuvwxyz]|n[acefgilopruz]|om|" +
            "p[aefghklmnrstwy]|qa|r[eosuw]|s[abcdeghijklmnortuvxyz]|t[cdfghjklmnortvwz]|" +
            "u[agksyz]|v[aceginu]|w[fs]|y[et]|z[amw]"
    private const val DEFAULT_TLDS =
        "biz|com|edu|gov|net|org|pro|web|xxx|aero|asia|coop|info|museum|name|shop|\u0440\u0444"
    private const val TLDS = "$DEFAULT_TLDS|$TWO_CHAR_TLDS|$XN"

    private const val SCHEMA_LIST = "http:|https:|ftp:|//|mailto:"
    private const val SCHEMA_PREFIX = "(^|(?!_)(?:[><\uFF5C]|$ZPC))"
    private const val HOST_FUZZY_TEST = "localhost|www\\.|\\.\\d{1,3}\\.|(?:\\.(?:$TLDS)(?:$ZPC|>|\\z))"
    private val EMAIL_FUZZY =
        "(^|$TEXT_SEPARATORS|\"|\\(|$ZC)($EMAIL_NAME@${HOST_FUZZY_STRICT.replace("%TLDS%", TLDS)})"
    private val LINK_NO_IP_FUZZY =
        "(^|(?![.:/\\-_@])(?:[$+<=>^`|\uFF5C]|$ZPC))" +
            "((?![$+<=>^`|\uFF5C])${HOST_PORT_NO_IP_FUZZY_STRICT.replace("%TLDS%", TLDS)}$PATH)"

    private val HTTP = "^//$AUTH${HOST_PORT_STRICT.replace("%TLDS%", TLDS)}$PATH"
    private const val PROTOCOL_RELATIVE =
        "^$AUTH(?:localhost|(?:(?:$DOMAIN)\\.)+$DOMAIN_ROOT)$PORT$HOST_TERMINATOR$PATH"
    private const val MAILTO = "^$EMAIL_NAME@$HOST_STRICT"

    private fun regex(source: String): Regex = Regex(source, RegexOption.IGNORE_CASE)

    val schemaTest = regex("$SCHEMA_PREFIX($SCHEMA_LIST)")
    val schemaSearch = schemaTest
    val schemaAtStart = regex("^$SCHEMA_PREFIX($SCHEMA_LIST)")
    val hostFuzzyTest = regex(HOST_FUZZY_TEST)
    val emailFuzzy = regex(EMAIL_FUZZY)
    val emailFuzzyGlobal = emailFuzzy
    val linkNoIpFuzzy = regex(LINK_NO_IP_FUZZY)
    val linkNoIpFuzzyGlobal = linkNoIpFuzzy
    val pretest = regex("($schemaTest)|($hostFuzzyTest)|@")
    val http = regex(HTTP)
    val protocolRelative = regex(PROTOCOL_RELATIVE)
    val mailto = regex(MAILTO)
}
