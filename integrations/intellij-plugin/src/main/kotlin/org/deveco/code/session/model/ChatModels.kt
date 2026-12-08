package org.deveco.code.session.model

import org.deveco.code.MyMessageBundle

internal data class EffortChoice(override val id: String, override val name: String) : LabeledChoice

internal fun effortDisplayName(id: String, fallback: String): String {
    val key = when (id.lowercase()) {
        "none" -> "composer.effort.none"
        "minimal" -> "composer.effort.minimal"
        "low" -> "composer.effort.low"
        "medium" -> "composer.effort.medium"
        "high" -> "composer.effort.high"
        "xhigh", "extra_high", "extra-high" -> "composer.effort.xhigh"
        "max" -> "composer.effort.max"
        "default" -> "composer.effort.default"
        else -> null
    }
    return key?.let { MyMessageBundle.message(it) } ?: fallback
}

internal enum class PermissionMode(val id: String, private val labelKey: String) {
    RECOMMENDED("recommended", "permission.mode.recommended"),
    SANDBOX("sandbox", "permission.mode.default"),
    AUTO("auto", "permission.mode.auto"),
    ;

    val label: String get() = MyMessageBundle.message(labelKey)
}
