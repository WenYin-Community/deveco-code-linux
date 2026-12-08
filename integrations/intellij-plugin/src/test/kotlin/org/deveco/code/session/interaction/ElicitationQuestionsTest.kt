package org.deveco.code.session.interaction

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.acp.ElicitationField
import org.deveco.code.acp.ElicitationOption
import org.deveco.code.acp.ElicitationRequest
import org.deveco.code.session.model.interaction.InteractionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ElicitationQuestionsTest {
    private val request = ElicitationRequest(
        sessionId = "session",
        title = "Deployment",
        fields = listOf(
            ElicitationField(
                key = "environment",
                title = "Environment",
                question = "Where should it run?",
                options = listOf(ElicitationOption("prod", "Production", "Production cluster")),
                multiple = false,
                required = true,
                allowCustom = false,
            ),
            ElicitationField(
                key = "notes",
                title = "Notes",
                question = "Anything else?",
                options = emptyList(),
                multiple = true,
                required = false,
                allowCustom = true,
            ),
        ),
    )

    @Test
    fun `request fields and options map without changing labels`() {
        val fields = requestedFields(request)

        assertEquals(listOf("environment", "notes"), fields.map { it.key })
        assertEquals("Production", fields.first().options.single().label)
        assertEquals("Production cluster", fields.first().options.single().description)
        assertTrue(fields.first().required)
        assertTrue(fields.last().allowCustom)
    }

    @Test
    fun `suspended completer maps answers by field order and accepts`() {
        val response = completerResponse(
            request.fields,
            listOf(listOf("prod"), listOf("notify", "include logs")),
        )

        assertTrue(response.accepted)
        assertEquals(
            mapOf(
                "environment" to listOf("prod"),
                "notes" to listOf("notify", "include logs"),
            ),
            response.answers,
        )
    }

    @Test
    fun `dismiss and cancellation produce rejected responses`() {
        assertFalse(selectedElicitationResponse(null).accepted)
        assertTrue(selectedElicitationResponse(null).answers.isEmpty())

        val cancelled = cancelledElicitationResponse()
        assertFalse(cancelled.accepted)
        assertTrue(cancelled.answers.isEmpty())

        val completerCancelled = completerResponse(request.fields, null)
        assertFalse(completerCancelled.accepted)
        assertTrue(completerCancelled.answers.isEmpty())
    }

    @Test
    fun `recovered pending question rebuilds fields and ordered answers`() {
        val question = DevEcoHttpApi.PendingQuestion(
            id = "question-1",
            sessionId = "session",
            fields = listOf(
                DevEcoHttpApi.PendingQuestionField(
                    header = "Runtime",
                    question = "Choose runtime",
                    options = listOf(DevEcoHttpApi.PendingQuestionOption("Node", "Node.js")),
                    multiple = false,
                    custom = false,
                ),
                DevEcoHttpApi.PendingQuestionField(
                    header = "Targets",
                    question = "Choose targets",
                    options = emptyList(),
                    multiple = true,
                    custom = true,
                ),
            ),
        )
        val recovered = recoveredElicitation(question, "question-1", null)
        val answers = orderedPendingAnswers(
            question,
            mapOf(
                "question_1" to listOf("web", "native"),
                "question_0" to listOf("Node"),
            ),
        )

        assertEquals("Runtime", recovered.title)
        assertEquals(listOf("question_0", "question_1"), recovered.fields.map { it.key })
        assertEquals("Node", recovered.fields.first().options.single().label)
        assertEquals("Node.js", recovered.fields.first().options.single().description)
        assertEquals(listOf(listOf("Node"), listOf("web", "native")), answers)
        assertNull(orderedPendingAnswers(question, null))
    }

    @Test
    fun `question submit returns answers and clears pending card`() = runBlocking {
        val host = InteractionTestHost()
        val questions = ElicitationQuestions(host)
        val response = async(Dispatchers.Unconfined) { questions.handle(request) }
        val item = host.conversation.questionInteractions.values
            .firstOrNull { it.state == InteractionState.PENDING }

        assertTrue(item != null)
        item?.let {
            questions.submit(
                it.id,
                mapOf(
                    "environment" to listOf("prod"),
                    "notes" to listOf("notify"),
                ),
            )
        }

        val result = response.await()
        assertTrue(result?.accepted == true)
        assertEquals(
            mapOf(
                "environment" to listOf("prod"),
                "notes" to listOf("notify"),
            ),
            result?.answers,
        )
        assertTrue(
            host.conversation.questionInteractions.values.none { it.state == InteractionState.PENDING },
        )
    }

    @Test
    fun `dismiss cancels the displayed question`() = runBlocking {
        val host = InteractionTestHost()
        val questions = ElicitationQuestions(host)
        val response = async(Dispatchers.Unconfined) { questions.handle(request) }

        questions.dismiss()

        val result = response.await()
        assertFalse(result?.accepted == true)
        assertTrue(result?.answers?.isEmpty() == true)
        assertTrue(
            host.conversation.questionInteractions.values.none { it.state == InteractionState.PENDING },
        )
    }

    @Test
    fun `cancel pending returns rejected response`() = runBlocking {
        val host = InteractionTestHost()
        val questions = ElicitationQuestions(host)
        val response = async(Dispatchers.Unconfined) { questions.handle(request) }
        assertTrue(
            host.conversation.questionInteractions.values.any { it.state == InteractionState.PENDING },
        )

        questions.cancelPending()

        val result = response.await()
        assertFalse(result?.accepted == true)
        assertTrue(
            host.conversation.questionInteractions.values.none { it.state == InteractionState.PENDING },
        )
    }

    @Test
    fun `mismatched or disposed sessions are ignored`() = runBlocking {
        val host = InteractionTestHost()
        val questions = ElicitationQuestions(host)

        assertNull(questions.handle(request.copy(sessionId = "other")))
        host.disposed = true
        assertNull(questions.handle(request))
    }
}
