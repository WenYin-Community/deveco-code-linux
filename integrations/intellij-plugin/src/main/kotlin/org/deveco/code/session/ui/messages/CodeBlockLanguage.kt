package org.deveco.code.session.ui.messages

private val LANGUAGE_LABELS = mapOf(
    "ets" to "ArkTS",
    "arkts" to "ArkTS",
    "ts" to "TypeScript",
    "typescript" to "TypeScript",
    "tsx" to "TSX",
    "js" to "JavaScript",
    "javascript" to "JavaScript",
    "jsx" to "JSX",
    "kt" to "Kotlin",
    "kotlin" to "Kotlin",
    "kts" to "Kotlin Script",
    "java" to "Java",
    "py" to "Python",
    "python" to "Python",
    "rb" to "Ruby",
    "ruby" to "Ruby",
    "go" to "Go",
    "golang" to "Go",
    "rs" to "Rust",
    "rust" to "Rust",
    "c" to "C",
    "cpp" to "C++",
    "c++" to "C++",
    "cc" to "C++",
    "cxx" to "C++",
    "cs" to "C#",
    "csharp" to "C#",
    "c#" to "C#",
    "swift" to "Swift",
    "dart" to "Dart",
    "php" to "PHP",
    "lua" to "Lua",
    "r" to "R",
    "scala" to "Scala",
    "groovy" to "Groovy",
    "gradle" to "Gradle",
    "sh" to "Shell",
    "bash" to "Shell",
    "zsh" to "Shell",
    "shell" to "Shell",
    "console" to "Shell",
    "ps1" to "PowerShell",
    "powershell" to "PowerShell",
    "bat" to "Batch",
    "batch" to "Batch",
    "cmd" to "Batch",
    "json" to "JSON",
    "json5" to "JSON5",
    "yaml" to "YAML",
    "yml" to "YAML",
    "toml" to "TOML",
    "ini" to "INI",
    "xml" to "XML",
    "html" to "HTML",
    "htm" to "HTML",
    "css" to "CSS",
    "scss" to "SCSS",
    "sass" to "Sass",
    "less" to "Less",
    "sql" to "SQL",
    "md" to "Markdown",
    "markdown" to "Markdown",
    "diff" to "Diff",
    "patch" to "Diff",
    "dockerfile" to "Dockerfile",
    "docker" to "Dockerfile",
    "makefile" to "Makefile",
    "make" to "Makefile",
    "graphql" to "GraphQL",
    "gql" to "GraphQL",
    "proto" to "Protocol Buffers",
    "protobuf" to "Protocol Buffers",
    "vue" to "Vue",
    "svelte" to "Svelte",
    "fsharp" to "F#",
    "f#" to "F#",
    "objective-c" to "Objective-C",
    "objc" to "Objective-C",
    "objective-cpp" to "Objective-C++",
    "objcpp" to "Objective-C++",
    "text" to "Text",
    "txt" to "Text",
    "plaintext" to "Text",
    "output" to "Output",
    "http" to "HTTP",
)

private val LANGUAGE_EXTENSIONS = mapOf(
    "ets" to "ets",
    "arkts" to "ets",
    "ts" to "ts",
    "typescript" to "ts",
    "tsx" to "tsx",
    "js" to "js",
    "javascript" to "js",
    "jsx" to "jsx",
    "kt" to "kt",
    "kotlin" to "kt",
    "kts" to "kts",
    "java" to "java",
    "py" to "py",
    "python" to "py",
    "rb" to "rb",
    "ruby" to "rb",
    "go" to "go",
    "golang" to "go",
    "rs" to "rs",
    "rust" to "rs",
    "c" to "c",
    "cpp" to "cpp",
    "c++" to "cpp",
    "cc" to "cpp",
    "cxx" to "cpp",
    "cs" to "cs",
    "csharp" to "cs",
    "c#" to "cs",
    "swift" to "swift",
    "dart" to "dart",
    "php" to "php",
    "lua" to "lua",
    "r" to "r",
    "scala" to "scala",
    "groovy" to "groovy",
    "gradle" to "gradle",
    "sh" to "sh",
    "bash" to "sh",
    "zsh" to "sh",
    "shell" to "sh",
    "console" to "sh",
    "ps1" to "ps1",
    "powershell" to "ps1",
    "bat" to "bat",
    "batch" to "bat",
    "cmd" to "bat",
    "json" to "json",
    "json5" to "json5",
    "yaml" to "yaml",
    "yml" to "yaml",
    "toml" to "toml",
    "ini" to "ini",
    "xml" to "xml",
    "html" to "html",
    "htm" to "html",
    "css" to "css",
    "scss" to "scss",
    "sass" to "sass",
    "less" to "less",
    "sql" to "sql",
    "md" to "md",
    "markdown" to "md",
    "diff" to "diff",
    "patch" to "diff",
    "dockerfile" to "dockerfile",
    "docker" to "dockerfile",
    "makefile" to "mk",
    "make" to "mk",
    "graphql" to "graphql",
    "gql" to "graphql",
    "proto" to "proto",
    "protobuf" to "proto",
    "vue" to "vue",
    "svelte" to "svelte",
    "fsharp" to "fs",
    "f#" to "fs",
    "objective-c" to "m",
    "objc" to "m",
    "objective-cpp" to "mm",
    "objcpp" to "mm",
    "text" to "txt",
    "txt" to "txt",
    "plaintext" to "txt",
    "output" to "txt",
    "http" to "http",
)

private val LANGUAGE_IDS = mapOf(
    "ets" to "extendtypescript",
    "arkts" to "extendtypescript",
    "ts" to "typescript",
    "typescript" to "typescript",
    "tsx" to "typescript",
    "js" to "javascript",
    "javascript" to "javascript",
    "jsx" to "javascript",
    "kt" to "kotlin",
    "kotlin" to "kotlin",
    "kts" to "kotlin",
    "py" to "python",
    "python" to "python",
    "rb" to "ruby",
    "ruby" to "ruby",
    "go" to "go",
    "golang" to "go",
    "rs" to "rust",
    "rust" to "rust",
    "c++" to "cpp",
    "cc" to "cpp",
    "cxx" to "cpp",
    "cs" to "csharp",
    "c#" to "csharp",
    "csharp" to "csharp",
    "sh" to "shell",
    "bash" to "shell",
    "zsh" to "shell",
    "shell" to "shell",
    "console" to "shell",
    "ps1" to "powershell",
    "powershell" to "powershell",
    "md" to "markdown",
    "markdown" to "markdown",
    "yml" to "yaml",
    "yaml" to "yaml",
    "htm" to "html",
    "html" to "html",
    "docker" to "dockerfile",
    "dockerfile" to "dockerfile",
    "make" to "makefile",
    "makefile" to "makefile",
    "gql" to "graphql",
    "graphql" to "graphql",
    "protobuf" to "protobuf",
    "proto" to "protobuf",
    "f#" to "fsharp",
    "fsharp" to "fsharp",
    "objc" to "objectivec",
    "objective-c" to "objectivec",
    "text" to "TEXT",
    "txt" to "TEXT",
    "plaintext" to "TEXT",
    "output" to "TEXT",
)

private val FILE_HINT_METADATA = Regex(
    """\b(?:title|file|filename|path|name)\b\s*=\s*(?:"([^"]+)"|'([^']+)'|([^\s]+))""",
    RegexOption.IGNORE_CASE,
)

private val BARE_FILE_HINT = Regex("""(?:^|\s)([^\s=]*[./\\][^\s=]*)""")

private val REMOTE_REFERENCE = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://""")

private val INVALID_FILE_NAME_CHARS = Regex("""[\u0000-\u001F<>:"/\\|?*]""")

private val EXTENSION_LANGUAGES = mapOf(
    "ets" to "ets",
    "ts" to "typescript",
    "tsx" to "typescript",
    "js" to "javascript",
    "jsx" to "javascript",
    "kt" to "kotlin",
    "kts" to "kotlin",
    "java" to "java",
    "py" to "python",
    "rb" to "ruby",
    "go" to "go",
    "rs" to "rust",
    "c" to "c",
    "h" to "c",
    "cpp" to "cpp",
    "cc" to "cpp",
    "cxx" to "cpp",
    "hpp" to "cpp",
    "hh" to "cpp",
    "cs" to "csharp",
    "swift" to "swift",
    "dart" to "dart",
    "php" to "php",
    "lua" to "lua",
    "r" to "r",
    "scala" to "scala",
    "groovy" to "groovy",
    "gradle" to "gradle",
    "sh" to "sh",
    "bash" to "bash",
    "zsh" to "zsh",
    "ps1" to "ps1",
    "bat" to "bat",
    "json" to "json",
    "json5" to "json5",
    "yaml" to "yaml",
    "yml" to "yaml",
    "toml" to "toml",
    "ini" to "ini",
    "xml" to "xml",
    "html" to "html",
    "htm" to "html",
    "css" to "css",
    "scss" to "scss",
    "sass" to "sass",
    "less" to "less",
    "sql" to "sql",
    "md" to "markdown",
    "markdown" to "markdown",
    "diff" to "diff",
    "patch" to "diff",
    "graphql" to "graphql",
    "gql" to "graphql",
    "proto" to "proto",
    "vue" to "vue",
    "svelte" to "svelte",
    "fs" to "fsharp",
    "m" to "objective-c",
    "mm" to "objective-cpp",
)

internal fun fenceLanguageLabel(raw: String?): String? {
    val language = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return LANGUAGE_LABELS[language.lowercase()] ?: language
}

internal fun fenceLanguageToken(info: String?): String? {
    val trimmed = info?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return trimmed.substringBefore(' ').substringBefore('\t')
        .takeIf { token ->
            token.isNotEmpty() &&
                !token.contains('=') &&
                !token.contains('/') &&
                !token.contains('\\') &&
                !token.contains('.')
        }
}

internal fun fenceFileHint(info: String?): String? {
    val trimmed = info?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val metadata = FILE_HINT_METADATA.find(trimmed)
        ?.groupValues
        ?.drop(1)
        ?.firstOrNull { it.isNotBlank() }
    return (metadata ?: BARE_FILE_HINT.find(trimmed)?.groupValues?.get(1))
        ?.trim()
        ?.takeIf { hint ->
            hint.isNotEmpty() &&
                !hint.startsWith("{") &&
                !REMOTE_REFERENCE.containsMatchIn(hint)
        }
}

internal fun fenceFileLabel(raw: String?): String? {
    val baseName = raw
        ?.trim()
        ?.replace('\\', '/')
        ?.substringAfterLast('/')
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it != "." && it != ".." }
        ?: return null
    return baseName.take(80)
}

internal fun fenceLanguageFromFileName(raw: String?): String? {
    val extension = fenceFileLabel(raw)
        ?.substringAfterLast('.', "")
        ?.lowercase()
        ?.takeIf { it.isNotEmpty() }
        ?: return null
    return EXTENSION_LANGUAGES[extension]
}

internal fun fenceFileExtension(raw: String?): String {
    val language = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return "txt"
    return LANGUAGE_EXTENSIONS[language]
        ?: language
            .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            .take(16)
            .ifEmpty { "txt" }
}

internal fun fenceScratchFileName(language: String?, fileNameHint: String? = null): String {
    val hint = fileNameHint?.trim().orEmpty()
    val label = fenceFileLabel(hint)
    val safeLabel = label?.let { INVALID_FILE_NAME_CHARS.replace(it, "_").trim().trimEnd('.') }
        ?.takeIf { it.isNotEmpty() }
    val hasPath = hint.contains('/') || hint.contains('\\')
    val hasExtension = safeLabel?.let { it.contains('.') && !it.endsWith('.') } == true
    if (safeLabel != null && (hasExtension || hasPath)) {
        return if (hasExtension) safeLabel else "$safeLabel.${fenceFileExtension(language)}"
    }
    return "snippet.${fenceFileExtension(language)}"
}

internal fun fenceLanguageId(raw: String?): String? {
    val language = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return LANGUAGE_IDS[language] ?: language
}
