package org.deveco.code.session.model.prompt

import org.deveco.code.session.model.FileReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PromptDraftTest {
    @Test
    fun `file attachment and file reference use the same context part`() {
        val draft = PromptDraft()
        val reference = FileReference("/tmp/Main.kt", 1, 3, "selected")

        draft.addImageAttachment("/tmp/first.png", "first.png", "image/png")
        draft.addFileMention("/tmp/second.txt")
        draft.removeAttachmentAt(0)
        draft.addFileReference(reference)

        assertTrue(draft.attachments.isEmpty())
        assertEquals(
            listOf("/tmp/second.txt", "/tmp/Main.kt"),
            draft.fileReferences.map { it.path },
        )
        assertTrue(draft.parts.all { it is PromptPart.ResourceLink || it is PromptPart.Resource })
        assertEquals(2, draft.parts.size)

        draft.clearFileReferences()
        assertTrue(draft.fileReferences.isEmpty())
    }

    @Test
    fun `external attachment stores content with its resource URL`() {
        val draft = PromptDraft().apply {
            addFileAttachment("/tmp/notes.txt", "notes.txt", "text/plain", "attached notes")
        }

        val part = draft.parts.single() as PromptPart.Resource.Text
        assertEquals(pathToPromptUri("/tmp/notes.txt"), part.uri)
        assertEquals("attached notes", part.text)
        assertEquals("notes.txt", part.name)
        assertEquals("text/plain", part.mimeType)
    }

    @Test
    fun `file attachment and file mention deduplicate by path`() {
        val draft = PromptDraft().apply {
            addFileMention("/tmp/workspace.json")
            addFileReference(FileReference("/tmp/workspace.json", 0, 0))
        }

        assertEquals(1, draft.parts.size)
        assertTrue(draft.parts.single() is PromptPart.ResourceLink)
        assertEquals("/tmp/workspace.json", draft.fileReferences.single().path)
    }

    @Test
    fun `restore preserves context part order and part types`() {
        val source = PromptDraft().apply {
            text = "restored"
            addFileMention("/tmp/one.txt")
            addEditorSelection("/tmp/Selected.kt", 2, 5, "unsaved")
            addFileMention("src/Main.kt")
            addImageAttachment("/tmp/two.png", "two.png", "image/png")
        }
        val prompt = source.snapshot()
        val draft = PromptDraft()

        draft.restore(prompt)

        assertEquals("restored", draft.text)
        assertEquals(prompt.contextParts, draft.parts.toList())
        assertEquals(
            listOf("ResourceLink", "Text", "ResourceLink", "Image"),
            draft.parts.map { it::class.simpleName },
        )
        val selection = draft.parts.filterIsInstance<PromptPart.Resource.Text>().single()
        assertEquals("unsaved", selection.text)
        assertEquals("L2-L5", java.net.URI(selection.uri).rawFragment)
    }

    @Test
    fun `restore preserves context before text`() {
        val source = PromptDraft().apply {
            addFileMention("/tmp/notes.txt")
            text = "/compact"
        }
        val restored = PromptDraft().apply { restore(source.snapshot()) }

        assertTrue(restored.snapshot().parts.first() is PromptPart.ResourceLink)
    }

    @Test
    fun `edit restore skips unsupported attachments but keeps text and supported parts`() {
        val source = PromptDraft().apply {
            text = "edited message"
            addFileAttachment("/tmp/notes.txt", "notes.txt", "text/plain", "attached notes")
            addFileMention("/tmp/Main.kt")
            addImageAttachment("/tmp/icon.png", "icon.png", "image/png")
            addLegacyBlob("/tmp/archive.zip", "archive.zip", "application/zip", "AA==")
        }
        val draft = PromptDraft()

        draft.restoreForEdit(source.snapshot())

        assertEquals("edited message", draft.text)
        assertEquals(null, draft.unsupportedAttachmentAdvice())
        assertEquals(listOf("Main.kt"), draft.fileReferences.map { it.fileName })
        assertEquals(listOf("notes.txt", "icon.png"), draft.attachments.map { it.promptName() })
    }

    @Test
    fun `ordinary restore keeps unsupported attachments`() {
        val source = PromptDraft().apply {
            addLegacyBlob("/tmp/archive.zip", "archive.zip", "application/zip", "AA==")
        }

        val draft = PromptDraft().apply { restore(source.snapshot()) }

        assertEquals(listOf("archive.zip (application/zip)"), draft.unsupportedAttachmentNames())
    }

    @Test
    fun `restore derives file references directly from submitted parts`() {
        val source = PromptDraft().apply {
            addFileMention("/tmp/notes.txt")
            addFileMention("src/Main.kt")
        }
        val draft = PromptDraft()

        draft.restore(source.snapshot())

        assertTrue(draft.attachments.isEmpty())
        assertEquals(listOf("notes.txt", "Main.kt"), draft.fileReferences.map { it.fileName })
    }

    @Test
    fun `snapshot captures one complete draft without reading disk`() {
        val draft = PromptDraft().apply {
            text = "/review\n\nreview"
            addEditorSelection("src/Main.kt", 2, 4, "unsaved editor text")
            addFileMention("/tmp/notes.txt")
        }

        val prompt = draft.snapshot()

        assertEquals("/review\n\nreview", prompt.text)
        assertEquals(listOf("/review\n\nreview"), prompt.parts.filterIsInstance<PromptPart.Text>().map { it.text })
        assertEquals(listOf("Main.kt", "notes.txt"), draft.fileReferences.map { it.fileName })
        val selection = prompt.parts.filterIsInstance<PromptPart.Resource.Text>().single()
        assertEquals("unsaved editor text", selection.text)
        assertTrue(prompt.parts.any { it is PromptPart.ResourceLink })
    }

    @Test
    fun `prepared image base64 is retained in the canonical prompt part`() {
        val draft = PromptDraft()
        val image = draft.addImageAttachment("/tmp/prepared.png", "prepared.png", "image/png")

        assertEquals(null, image.cachedBase64Content)
        draft.updateImageThumbnail("/tmp/prepared.png", byteArrayOf(1))
        image.seedBase64Content("AQID", "image/jpeg")

        val draftImage = draft.attachments.single() as PromptPart.Image
        val snapshotImage = draft.snapshot().attachmentParts.single() as PromptPart.Image
        assertEquals("AQID", draftImage.cachedBase64Content)
        assertEquals("AQID", snapshotImage.cachedBase64Content)
        assertTrue(draft.hasAttachments)
        assertEquals("image/jpeg", draftImage.mimeTypeForSend)
        assertTrue(draft.attachmentThumbnail("/tmp/prepared.png")!!.contentEquals(byteArrayOf(1)))
    }

    @Test
    fun `image attachment never becomes a file reference`() {
        val draft = PromptDraft().apply {
            addImageAttachment("/tmp/startIcon.png", "startIcon.png", "image/png")
        }

        assertTrue(draft.parts.single() is PromptPart.Image)
        assertTrue(draft.attachments.single() is PromptPart.Image)
        assertTrue(draft.fileReferences.isEmpty())
    }

    @Test
    fun `failed image attachment can be removed by path`() {
        val draft = PromptDraft().apply {
            addImageAttachment("/tmp/failed.png", "failed.png", "image/png")
        }

        assertTrue(draft.removeAttachmentByPath("/tmp/failed.png"))
        assertTrue(draft.attachments.isEmpty())
        assertFalse(draft.hasAttachments)
        assertFalse(draft.removeAttachmentByPath("/tmp/failed.png"))
    }

    @Test
    fun `attachment parts distinguish images resources and range references`() {
        val prompt = Prompt(
            listOf(
                PromptPart.Image("/tmp/image.png", "image.png", "image/png"),
                PromptPart.Resource.Text("file:///tmp/notes.txt", "notes"),
                PromptPart.Resource.Text("file:///tmp/Main.kt#L1-L2", "selection"),
                PromptPart.ResourceLink("file:///tmp/Other.kt", "Other.kt"),
            ),
        )

        assertEquals(2, prompt.attachmentParts.size)
        assertTrue(prompt.attachmentParts.first() is PromptPart.Image)
        assertTrue(prompt.attachmentParts.last() is PromptPart.Resource.Text)
    }

    @Test
    fun `same file with distinct ranges remains two context parts`() {
        val draft = PromptDraft().apply {
            addFileReference(FileReference("/tmp/Main.kt", 1, 5, "first"))
            addFileReference(FileReference("/tmp/Main.kt", 10, 20, "second"))
        }

        assertEquals(
            listOf(1..5, 10..20),
            draft.parts
                .filterIsInstance<PromptPart.Resource.Text>()
                .map { promptLineRange(it.uri) },
        )
        assertEquals(
            listOf("first", "second"),
            draft.parts.filterIsInstance<PromptPart.Resource.Text>().map { it.text },
        )
    }

    @Test
    fun `selected text replaces a plain link for the same range`() {
        val draft = PromptDraft().apply {
            addFileMention(FileReference("/tmp/Main.kt", 1, 5))
            addFileReference(FileReference("/tmp/Main.kt", 1, 5, "selected"))
        }

        val part = draft.parts.single() as PromptPart.Resource.Text
        assertEquals("selected", part.text)
        assertEquals(1..5, promptLineRange(part.uri))
    }

    @Test
    fun `same slot upgrades link to blob then to text`() {
        val draft = PromptDraft().apply {
            addFileMention("/tmp/notes.txt")
            addLegacyBlob("/tmp/notes.txt", "notes.txt", "text/plain", "bm90ZXM=")
        }

        assertTrue(draft.parts.single() is PromptPart.Resource.Blob)

        draft.addContextPart(
            PromptPart.Resource.Text(
                uri = pathToPromptUri("/tmp/notes.txt"),
                text = "selected notes",
                name = "notes.txt",
            ),
        )

        assertEquals("selected notes", (draft.parts.single() as PromptPart.Resource.Text).text)
    }

    @Test
    fun `same slot never downgrades text`() {
        val draft = PromptDraft().apply {
            addContextPart(
                PromptPart.Resource.Text(
                    uri = pathToPromptUri("/tmp/notes.txt"),
                    text = "selected notes",
                    name = "notes.txt",
                ),
            )
            addLegacyBlob("/tmp/notes.txt", "notes.txt", "text/plain", "bm90ZXM=")
            addFileMention("/tmp/notes.txt")
        }

        assertEquals("selected notes", (draft.parts.single() as PromptPart.Resource.Text).text)
    }

    @Test
    fun `restore normalizes duplicate slots by priority`() {
        val uri = pathToPromptUri("/tmp/notes.txt")
        val draft = PromptDraft()

        draft.restore(
            Prompt(
                listOf(
                    PromptPart.ResourceLink(uri, "notes.txt"),
                    PromptPart.Resource.Blob(uri, "notes.txt", "text/plain", "bm90ZXM="),
                    PromptPart.Resource.Text(uri, "first selection", "notes.txt"),
                    PromptPart.Resource.Text(uri, "second selection", "notes.txt"),
                ),
            ),
        )

        val restored = draft.parts.single() as PromptPart.Resource.Text
        assertEquals("first selection", restored.text)
    }

    @Test
    fun `duplicate image attachment returns the canonical draft image`() {
        val draft = PromptDraft()
        val first = draft.addImageAttachment("/tmp/icon.png", "icon.png", "image/png")
        val second = draft.addImageAttachment("/tmp/icon.png", "icon-copy.png", "image/png")

        assertTrue(first === second)
        assertTrue(draft.parts.single() === first)
    }

    @Test
    fun `unsupported attachment names list only non-text resources`() {
        val draft = PromptDraft()
        draft.addText("hello")
        draft.addLegacyBlob("/tmp/a.txt", "a.txt", "text/plain", "aGk=")
        draft.addLegacyBlob("/tmp/b.bin", "b.bin", "application/octet-stream", "AA==")
        draft.addImageAttachment("/tmp/c.png", "c.png", "image/png")

        assertEquals(listOf("b.bin (application/octet-stream)"), draft.unsupportedAttachmentNames())
    }

    @Test
    fun `detached copy preserves the original edit draft when send consumes context`() {
        val original = PromptDraft().apply {
            text = "edited"
            addFileMention("/tmp/notes.txt")
            addImageAttachment("/tmp/icon.png", "icon.png", "image/png")
        }

        val copy = original.detachedCopy()
        copy.clearContext()

        assertEquals("edited", original.text)
        assertEquals(2, original.parts.size)
        assertEquals(listOf("notes.txt"), original.fileReferences.map { it.fileName })
        assertTrue(copy.parts.isEmpty())
    }

    private fun PromptDraft.addLegacyBlob(path: String, name: String, mimeType: String, base64Content: String) {
        addContextPart(
            PromptPart.Resource.Blob(
                uri = pathToPromptUri(path),
                name = name,
                mimeType = mimeType,
                base64Content = base64Content,
            ),
        )
    }
}
