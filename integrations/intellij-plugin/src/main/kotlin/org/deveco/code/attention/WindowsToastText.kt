package org.deveco.code.attention

internal const val NOTIFIER_AUMID = "Huawei.DevEcoCode"
internal const val NOTIFIER_DISPLAY_NAME = "DevEco Code"

/** Removes characters that are not legal in XML 1.0 text (notably C0 controls). */
internal fun stripXmlControlChars(value: String): String = value.replace(XML_CONTROL_CHARS, "")

internal fun escapeXmlText(value: String): String = stripXmlControlChars(value)
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

private val XML_CONTROL_CHARS =
    Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F-\\u009F\\uFFFE\\uFFFF]")
