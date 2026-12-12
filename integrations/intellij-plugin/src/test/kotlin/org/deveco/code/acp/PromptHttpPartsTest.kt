package org.deveco.code.acp

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PromptHttpPartsTest {
    @Test
    fun `converts text image and resources to legacy prompt payload parts`() {
        val image = PromptPart.Image(
            path = null,
            name = "screen.png",
            mimeType = "image/png",
            initialBase64Content = "YWJj",
        )
        val reference = PromptPart.ResourceLink(
            uri = pathToPromptUri("/tmp/Main.ets", 2..4),
            name = "Main.ets",
        )
        val selectedText = PromptPart.Resource.Text(
            uri = pathToPromptUri("/tmp/Main.ets", 2..4),
            text = "selected code",
            name = "Main.ets",
        )
        val prompt = Prompt(
            listOf(
                PromptPart.Text("continue"),
                image,
                reference,
                selectedText,
            ),
        )

        val parts = prompt.toHttpPromptParts()

        assertEquals(4, parts.size)
        assertEquals("text", parts[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("continue", parts[0].jsonObject["text"]?.jsonPrimitive?.content)

        val imagePart = parts[1].jsonObject
        assertEquals("file", imagePart["type"]?.jsonPrimitive?.content)
        assertEquals("image/png", imagePart["mime"]?.jsonPrimitive?.content)
        assertEquals("data:image/png;base64,YWJj", imagePart["url"]?.jsonPrimitive?.content)
        assertEquals("screen.png", imagePart["filename"]?.jsonPrimitive?.content)

        val referencePart = parts[2].jsonObject
        assertEquals("file", referencePart["type"]?.jsonPrimitive?.content)
        assertTrue(referencePart["url"]?.jsonPrimitive?.content.orEmpty().startsWith("file:"))
        assertEquals("Main.ets", referencePart["filename"]?.jsonPrimitive?.content)

        val selectedPart = parts[3].jsonObject
        assertEquals("text", selectedPart["type"]?.jsonPrimitive?.content)
        assertEquals("selected code", selectedPart["text"]?.jsonPrimitive?.content)
        assertFalse(selectedPart["metadata"]?.jsonObject?.isEmpty() ?: true)
    }

    @Test
    fun `honours cancellation before materializing an image`() {
        val prompt = Prompt(
            listOf(
                PromptPart.Image(
                    path = "/missing/image.png",
                    name = "image.png",
                    mimeType = "image/png",
                ),
            ),
        )

        val failure = runCatching { prompt.toHttpPromptParts { true } }.exceptionOrNull()

        assertTrue(failure is java.util.concurrent.CancellationException)
    }
}
