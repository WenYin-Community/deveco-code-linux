package org.deveco.code.session.model.configuration

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ModelCapabilitiesTest {

    @Test
    fun `bundled text-only models reject image attachments`() {
        assertFalse(ModelCapabilities.supportsImages("deveco", "glm-5.1"))
        assertFalse(ModelCapabilities.supportsImages("deveco", "GLM-5.3"))
        // Provider/model ids are matched case-insensitively.
        assertFalse(ModelCapabilities.supportsImages("DEVECO", "GLM-5.1"))
    }

    @Test
    fun `all other models keep image support`() {
        // The selector's display name is not a provider id and never matches.
        assertTrue(ModelCapabilities.supportsImages("Deveco Code", "GLM-5.1"))
        // Newer bundled models are not on the text-only list yet.
        assertTrue(ModelCapabilities.supportsImages("deveco", "GLM-5.5"))
        // A same-named model from a different provider must not be blocked.
        assertTrue(ModelCapabilities.supportsImages("Other", "GLM-5.3"))
        // Unknown/empty inputs default to supported.
        assertTrue(ModelCapabilities.supportsImages("", ""))
        assertTrue(ModelCapabilities.supportsImages("alibaba", "glm-5.3"))
    }

    @Test
    fun `model overload shares the same image capability gate`() {
        assertFalse(
            ModelCapabilities.supportsImages(
                ModelChoice(id = "text", name = "Text", providerId = "deveco", modelId = "glm-5.1"),
            ),
        )
        assertTrue(ModelCapabilities.supportsImages(model = null))
    }
}
