package org.deveco.code.session.replay

import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.junit.Assert.assertEquals
import org.junit.Test

internal class ReplayContextSelectionTest {
    @Test
    fun `cached attachments replace server attachments instead of merging`() {
        val serverImages = (1..4).map { index ->
            PromptPart.Image("/server/$index.png", "$index.png", "image/png")
        }
        val cachedImages = listOf(
            PromptPart.Image("/cache/first.png", "first.png", "image/png"),
        )

        val selected = selectReplayContext(
            serverPrompt = Prompt(serverImages),
            cachedAttachments = cachedImages,
            cachedFileReferences = emptyList(),
        )

        assertEquals(cachedImages, selected.attachments)
    }

    @Test
    fun `server context remains the fallback when legacy decorations are absent`() {
        val image = PromptPart.Image("/server/image.png", "image.png", "image/png")
        val reference = FileReference("/server/Main.kt", 1, 5)

        val selected = selectReplayContext(
            serverPrompt = Prompt(
                listOf(
                    image,
                    PromptPart.ResourceLink("file:///server/Main.kt#L1-L5", "Main.kt"),
                ),
            ),
            cachedAttachments = emptyList(),
            cachedFileReferences = emptyList(),
        )

        assertEquals(listOf(image), selected.attachments)
        assertEquals(listOf(reference), selected.fileReferences)
    }
}
