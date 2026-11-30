package org.deveco.code.session.model.prompt

import org.deveco.code.session.model.FileReference
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class PromptHistoryTest {
    @Test
    fun `empty history has no navigation target`() {
        val history = PromptHistory(ConversationThread("session"))

        assertNull(history.navigate(-1))
        assertNull(history.navigate(1))
    }

    @Test
    fun `history derives visible user messages newest first`() {
        val conversation = ConversationThread("session")
        conversation.append(user("user-1", "oldest"))
        conversation.append(user("hidden", "internal", internalOnly = true))
        conversation.append(user("user-2", "newest"))
        val history = PromptHistory(conversation)

        assertEquals(listOf("newest", "oldest"), history.prompts.map { it.text })
        assertEquals("newest", history.navigate(-1)?.text)
        assertEquals("oldest", history.navigate(-1)?.text)
        assertEquals("newest", history.navigate(1)?.text)
        assertNull(history.navigate(1))
    }

    @Test
    fun `hidden non-echo prompt remains recallable`() {
        val conversation = ConversationThread("session").apply {
            append(
                ConversationItem.user(
                    input = ConversationInput.text(id = "subtask", text = "/subtask do it", createdAt = 0),
                    internalOnly = true,
                ),
            )
        }

        assertEquals("/subtask do it", PromptHistory(conversation).navigate(-1)?.text)
    }

    @Test
    fun `consecutive duplicates share one history entry`() {
        val conversation = ConversationThread("session")
        conversation.append(user("user-1", "repeat"))
        conversation.append(user("user-2", "repeat"))
        val history = PromptHistory(conversation)

        assertEquals(listOf("repeat"), history.prompts.map { it.text })
    }

    @Test
    fun `history keeps the newest fifty submitted prompts`() {
        val conversation = ConversationThread("session")
        repeat(51) { conversation.append(user("user-$it", "prompt-$it")) }
        val history = PromptHistory(conversation)

        assertEquals(50, history.prompts.size)
        assertEquals("prompt-50", history.prompts.first().text)
        assertEquals("prompt-1", history.prompts.last().text)
    }

    @Test
    fun `file reference path text is removed while selected text remains canonical`() {
        val path = java.nio.file.Path.of("src/Main.kt").toAbsolutePath().toString()
        val draft = PromptDraft().apply {
            text = "review @$path carefully"
            addEditorSelection(path, 1, 3, "snapshot")
        }
        val conversation = ConversationThread("session").apply {
            append(user("user-1", draft.snapshot()))
        }

        val stored = PromptHistory(conversation).prompts.single()

        assertEquals("review  carefully", stored.text)
        assertEquals(
            FileReference(path, 1, 3, "snapshot"),
            stored.toFileReferences().single(),
        )
    }

    @Test
    fun `image payload remains available after history restore`() {
        val prompt = Prompt(
            listOf(
                PromptPart.Image(
                    path = "/tmp/screen.png",
                    mimeType = "image/png",
                    name = "screen.png",
                ),
            ),
        )
        val conversation = ConversationThread("session").apply {
            append(user("user-1", prompt))
        }

        val stored = PromptHistory(conversation).prompts.single()
        val attachment = stored.attachmentParts.single() as PromptPart.Image

        assertEquals("screen.png", attachment.name)
        assertEquals("/tmp/screen.png", attachment.path)
        assertEquals("image/png", attachment.mimeType)
    }

    @Test
    fun `attachments stored on the user message remain available`() {
        val attachment = PromptPart.Image(
            path = "/tmp/screen.png",
            name = "screen.png",
            mimeType = "image/png",
        )
        val draft = PromptDraft().apply {
            text = "look"
            parts += attachment
        }
        val conversation = ConversationThread("session").apply {
            append(user("user-1", draft.snapshot()))
        }

        val stored = PromptHistory(conversation).prompts.single()

        assertEquals("look", stored.text)
        assertEquals(listOf(attachment), stored.attachmentParts)
    }

    @Test
    fun `history stores a complete command and user draft as ordinary prompt text`() {
        val prompt = PromptDraft().apply { text = "/review\n\nuser" }.snapshot()
        val conversation = ConversationThread("session").apply {
            append(user("user-1", prompt))
        }

        val restored = PromptHistory(conversation).navigate(-1)!!

        assertEquals("/review\n\nuser", restored.text)
    }

    @Test
    fun `history excludes assistant-only parts from a visible prompt`() {
        val prompt = Prompt(
            listOf(
                PromptPart.Text("visible"),
                PromptPart.Text("model context", PromptAudience.ASSISTANT),
            ),
        )
        val conversation = ConversationThread("session").apply {
            append(user("user-1", prompt))
        }

        val stored = PromptHistory(conversation).prompts.single()

        assertEquals("visible", stored.text)
    }

    @Test
    fun `history prefers the original typed text over the echoed bubble text`() {
        val conversation = ConversationThread("session").apply {
            append(
                ConversationItem.user(
                    input = ConversationInput.fromPrompt(
                        id = "user-1",
                        prompt = Prompt(
                            parts = listOf(PromptPart.Text("/skill typed")),
                            expandedTextSnapshot = "expanded template",
                        ),
                        createdAt = 0,
                    ),
                ),
            )
        }

        assertEquals("/skill typed", PromptHistory(conversation).navigate(-1)?.text)
    }

    @Test
    fun `display snapshot does not split adjacent history entries`() {
        val conversation = ConversationThread("session")
        conversation.append(
            user(
                "user-1",
                Prompt(listOf(PromptPart.Text("repeat")), expandedTextSnapshot = "expanded once"),
            ),
        )
        conversation.append(
            user(
                "user-2",
                Prompt(listOf(PromptPart.Text("repeat")), expandedTextSnapshot = "expanded twice"),
            ),
        )

        assertEquals(listOf("repeat"), PromptHistory(conversation).prompts.map { it.text })
    }

    @Test
    fun `replacing one user message replaces its history entry`() {
        val conversation = ConversationThread("session")
        conversation.append(user("message-1", "first"))
        conversation.replaceMessageAt("message-1", user("message-1", "first\n\nsecond"))

        val history = PromptHistory(conversation)

        assertEquals(1, history.prompts.size)
        assertEquals("first\n\nsecond", history.prompts.single().text)
    }

    private fun user(id: String, text: String, internalOnly: Boolean = false): ConversationItem.User =
        ConversationItem.user(
            input = if (internalOnly) {
                ConversationInput.fromPrompt(
                    id = id,
                    prompt = Prompt(
                        listOf(PromptPart.Text(text, PromptAudience.ASSISTANT)),
                    ),
                    createdAt = 0,
                )
            } else {
                ConversationInput.text(id = id, text = text, createdAt = 0)
            },
            internalOnly = internalOnly,
        )

    private fun user(id: String, prompt: Prompt): ConversationItem.User = ConversationItem.user(
        input = ConversationInput.fromPrompt(id = id, prompt = prompt, createdAt = 0),
    )
}
