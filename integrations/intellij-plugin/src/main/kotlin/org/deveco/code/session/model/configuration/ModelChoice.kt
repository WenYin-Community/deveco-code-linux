package org.deveco.code.session.model.configuration

import org.deveco.code.session.model.LabeledChoice

internal data class ModelChoice(
    override val id: String,
    override val name: String,
    val providerId: String = "",
    val modelId: String = "",
    val details: ModelDetails? = null,
) : LabeledChoice

internal data class ModelDetails(
    val contextLimit: Long? = null,
    val inputLimit: Long? = null,
    val outputLimit: Long? = null,
    val inputCost: Double? = null,
    val outputCost: Double? = null,
    val cacheReadCost: Double? = null,
    val cacheWriteCost: Double? = null,
    val releaseDate: String? = null,
    val reasoning: Boolean = false,
    val toolCall: Boolean = false,
    val attachment: Boolean = false,
    val inputModalities: List<String> = emptyList(),
    val outputModalities: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = contextLimit == null &&
            inputLimit == null &&
            outputLimit == null &&
            releaseDate.isNullOrBlank() &&
            !reasoning &&
            !toolCall &&
            !attachment &&
            inputModalities.isEmpty() &&
            outputModalities.isEmpty()
}
