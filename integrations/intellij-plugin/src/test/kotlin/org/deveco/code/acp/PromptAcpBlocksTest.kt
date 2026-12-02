package org.deveco.code.acp

import com.agentclientprotocol.model.ContentBlock
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PromptAcpBlocksTest {
    @Test
    fun `image attachments are sent as image blocks`() {
        val prompt = Prompt(
            listOf(
                PromptPart.Image(
                    path = "/tmp/diagram.png",
                    name = "diagram.png",
                    mimeType = "image/png",
                    initialBase64Content = "AQID",
                ),
            ),
        )

        val image = prompt.toAcpBlocks().single() as ContentBlock.Image

        assertEquals("AQID", image.data)
        assertEquals("image/png", image.mimeType)
    }

    @Test
    fun `file attachments are sent as resource links`() {
        val uri = pathToPromptUri("/tmp/workspace.json")
        val prompt = Prompt(
            listOf(
                PromptPart.Text("inspect this"),
                PromptPart.ResourceLink(
                    uri = uri,
                    name = "workspace.json",
                ),
            ),
        )

        val blocks = prompt.toAcpBlocks()

        assertEquals(ContentBlock.Text("inspect this"), blocks[0])
        assertTrue(blocks[1] is ContentBlock.ResourceLink)
        val link = blocks[1] as ContentBlock.ResourceLink
        assertEquals("workspace.json", link.name)
        assertEquals(uri, link.uri)
    }

    @Test
    fun `legacy blob attachments are also sent as resource links`() {
        val uri = pathToPromptUri("/tmp/workspace.json")
        val prompt = Prompt(
            listOf(
                PromptPart.Resource.Blob(
                    uri = uri,
                    name = "workspace.json",
                    mimeType = "application/json",
                    base64Content = "e30=",
                ),
            ),
        )

        val link = prompt.toAcpBlocks().single() as ContentBlock.ResourceLink

        assertEquals("workspace.json", link.name)
        assertEquals(uri, link.uri)
    }
}
