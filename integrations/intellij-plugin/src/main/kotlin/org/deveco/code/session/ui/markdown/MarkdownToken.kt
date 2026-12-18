package org.deveco.code.session.ui.markdown

internal class MarkdownToken(var type: String, var tag: String, var nesting: Int) {
    val attrs: MutableMap<String, String> = mutableMapOf()
    var level: Int = 0
    var content: String = ""
    var markup: String = ""
    var info: String = ""
    var hidden: Boolean = false
    var block: Boolean = false
    var mapStart: Int = -1
    var mapEnd: Int = -1
    var children: MutableList<MarkdownToken>? = null
    val meta: MutableMap<String, Any?> = mutableMapOf()
}
