package org.deveco.code.session.model.configuration

/**
 * Composer attachment gates: which models accept image input. The bundled
 * DevEco Code provider's text-only models cannot process image attachments,
 * so the attachment menu disables its image entry for them. Every other model
 * (third-party or future multimodal) defaults to supported so a new model is
 * never blocked spuriously.
 */
internal object ModelCapabilities {
    // The config-option model value carries the lowercase provider id ("deveco");
    // "Deveco Code" is only the selector's display name, never a provider id.
    private val DEVECO_PROVIDER_IDS = setOf("deveco")

    // Bundled text-only models: no image input, so image attachments are off.
    private val TEXT_ONLY_MODEL_IDS = setOf("glm-5.1", "glm-5.3")

    fun supportsImages(model: ModelChoice?): Boolean = model == null || supportsImages(model.providerId, model.modelId)

    fun supportsImages(providerId: String, modelId: String): Boolean =
        providerId.lowercase() !in DEVECO_PROVIDER_IDS || modelId.lowercase() !in TEXT_ONLY_MODEL_IDS
}
