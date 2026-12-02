package org.deveco.code.session.interaction

import com.intellij.openapi.application.ApplicationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.acp.ElicitationField
import org.deveco.code.acp.ElicitationRequest
import org.deveco.code.acp.ElicitationResponse
import org.deveco.code.attention.AttentionEvent
import org.deveco.code.attention.AttentionRequest
import org.deveco.code.attention.SESSION_ATTENTION_CLEARED_TOPIC
import org.deveco.code.attention.SESSION_ATTENTION_TOPIC
import org.deveco.code.session.model.interaction.ElicitationFieldItem
import org.deveco.code.session.model.interaction.ElicitationOptionItem
import org.deveco.code.session.model.interaction.InteractionState
import org.deveco.code.session.model.interaction.QuestionInteraction
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class ElicitationQuestions(private val host: SessionInteractionHost) {
    @Volatile
    private var pendingResult: CompletableFuture<ElicitationResponse>? = null

    @Volatile
    private var activeInteractionId: String? = null

    @Volatile
    private var activeSubmit: ((Map<String, List<String>>?) -> Unit)? = null

    val handler: suspend (ElicitationRequest) -> ElicitationResponse? = ::handle

    suspend fun handle(request: ElicitationRequest): ElicitationResponse? {
        if (request.sessionId != host.sessionId || host.disposed) return null
        // Headless is fine: the card is state-driven and renders when an editor
        // re-attaches, and awaiting below suspends instead of parking a thread.
        host.log.info(
            "Elicitation accepted: sessionId=${host.sessionId}, project=${host.projectName}, " +
                "detached=${host.detached}, title=${request.title}, fields=${request.fields.size}",
        )
        val result = CompletableFuture<ElicitationResponse>()
        pendingResult = result
        val unregister = host.registerQuestionCompleter(host.sessionId) { answers ->
            result.complete(completerResponse(request.fields, answers))
        }
        val interactionId = "question-${request.sessionId}-${System.nanoTime()}"
        host.updateUi {
            if (result.isDone) return@updateUi
            activeInteractionId = interactionId
            activeSubmit = { answers ->
                completeInteraction(interactionId, answers)
                result.complete(selectedElicitationResponse(answers))
            }
            host.conversation.addQuestionInteraction(
                requestedInteraction(
                    request = request,
                    interactionId = interactionId,
                    activityId = host.conversation.interactionActivityId(),
                ),
            )
        }
        // A question toast cannot be answered inline: it only reopens the
        // session, and the desktop copy is closed once the card is resolved.
        host.messageBus.syncPublisher(SESSION_ATTENTION_TOPIC).onAttention(
            AttentionRequest(
                AttentionEvent.QUESTION,
                host.sessionId,
                detail = elicitationNotificationDetail(request),
                requestId = interactionId,
            ),
        )
        return try {
            result.awaitCancellable()
        } catch (cancelled: CancellationException) {
            cancelPending()
            throw cancelled
        } finally {
            unregister()
            if (pendingResult === result) pendingResult = null
            // Covers every resolution path: the in-IDE card, the HTTP completer
            // (registerQuestionCompleter) and cancellation.
            host.messageBus.syncPublisher(SESSION_ATTENTION_CLEARED_TOPIC).onCleared(interactionId)
        }
    }

    fun dismiss() {
        activeSubmit?.invoke(null)
    }

    fun submit(interactionId: String, answers: Map<String, List<String>>?) {
        if (interactionId != activeInteractionId) return
        activeSubmit?.invoke(answers)
    }

    fun cancelPending() {
        activeInteractionId?.let { id ->
            updateInteractionState(id, InteractionState.CANCELLED)
            host.messageBus.syncPublisher(SESSION_ATTENTION_CLEARED_TOPIC).onCleared(id)
        }
        activeInteractionId = null
        activeSubmit = null
        pendingResult?.complete(cancelledElicitationResponse())
        pendingResult = null
    }

    // A question asked while this controller was not the routed/visible one never
    // reaches handle; re-render it from the backend's pending list so reopening the
    // tab always surfaces an answerable card.
    fun recover() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val pendingQuestion = host.pendingQuestions().firstOrNull { it.sessionId == host.sessionId }
                ?: return@executeOnPooledThread
            host.updateUi {
                if (host.disposed || host.detached || activeInteractionId != null) return@updateUi
                val interactionId = "question-${pendingQuestion.id}"
                activeInteractionId = interactionId
                activeSubmit = { answers ->
                    completeInteraction(interactionId, answers)
                    val ordered = orderedPendingAnswers(pendingQuestion, answers)
                    // Answer through the owner's suspended RPC when it still exists;
                    // HTTP only when no controller owns the request anymore.
                    if (!host.completeQuestion(host.sessionId, ordered)) {
                        ApplicationManager.getApplication().executeOnPooledThread {
                            if (ordered == null) {
                                host.rejectQuestion(pendingQuestion.id)
                            } else {
                                host.replyQuestion(pendingQuestion.id, ordered)
                            }
                        }
                    }
                }
                host.conversation.addQuestionInteraction(
                    recoveredElicitation(
                        question = pendingQuestion,
                        interactionId = interactionId,
                        activityId = host.conversation.interactionActivityId(),
                    ),
                )
                host.log.info(
                    "Recovered pending question into UI: sessionId=${host.sessionId}, requestID=${pendingQuestion.id}",
                )
            }
        }
    }

    private fun completeInteraction(interactionId: String, answers: Map<String, List<String>>?) {
        host.conversation.updateQuestionInteraction(interactionId) {
            it.copy(
                state = if (answers == null) InteractionState.CANCELLED else InteractionState.ACCEPTED,
                answers = answers,
            )
        }
        if (activeInteractionId == interactionId) activeInteractionId = null
        activeSubmit = null
    }

    private fun updateInteractionState(id: String, state: InteractionState) {
        host.conversation.updateQuestionInteraction(id) { it.copy(state = state) }
    }
}

internal fun requestedFields(request: ElicitationRequest): List<ElicitationFieldItem> = request.fields.map { field ->
    ElicitationFieldItem(
        key = field.key,
        title = field.title,
        question = field.question,
        options = field.options.map { option ->
            ElicitationOptionItem(option.value, option.label, option.description)
        },
        multiple = field.multiple,
        required = field.required,
        allowCustom = field.allowCustom,
    )
}

internal fun requestedInteraction(
    request: ElicitationRequest,
    interactionId: String,
    activityId: String?,
): QuestionInteraction = QuestionInteraction(
    id = interactionId,
    state = InteractionState.PENDING,
    title = request.title,
    message = request.fields.joinToString("\n") { it.question },
    fields = requestedFields(request),
    activityId = activityId,
)

internal fun completerResponse(fields: List<ElicitationField>, answers: List<List<String>>?): ElicitationResponse =
    if (answers == null) {
        cancelledElicitationResponse()
    } else {
        ElicitationResponse(
            answers = fields.mapIndexed { index, field ->
                field.key to answers.getOrNull(index).orEmpty()
            }.toMap(),
            accepted = true,
        )
    }

internal fun selectedElicitationResponse(answers: Map<String, List<String>>?): ElicitationResponse =
    ElicitationResponse(
        answers = answers.orEmpty(),
        accepted = answers != null,
    )

internal fun cancelledElicitationResponse(): ElicitationResponse =
    ElicitationResponse(answers = emptyMap(), accepted = false)

internal fun recoveredFields(question: DevEcoHttpApi.PendingQuestion): List<ElicitationFieldItem> =
    question.fields.mapIndexed { index, field ->
        ElicitationFieldItem(
            key = "question_$index",
            title = field.header,
            question = field.question,
            options = field.options.map { ElicitationOptionItem(it.label, it.label, it.description) },
            multiple = field.multiple,
            required = true,
            allowCustom = field.custom,
        )
    }

internal fun recoveredElicitation(
    question: DevEcoHttpApi.PendingQuestion,
    interactionId: String,
    activityId: String?,
): QuestionInteraction = QuestionInteraction(
    id = interactionId,
    state = InteractionState.PENDING,
    title = question.fields.firstOrNull()?.header?.takeIf { it.isNotBlank() } ?: "Question",
    message = question.fields.joinToString("\n") { it.question },
    fields = recoveredFields(question),
    activityId = activityId,
)

internal fun orderedPendingAnswers(
    question: DevEcoHttpApi.PendingQuestion,
    answers: Map<String, List<String>>?,
): List<List<String>>? = answers?.let { selected ->
    question.fields.indices.map { index -> selected["question_$index"].orEmpty() }
}

/**
 * Body for a question toast: the asked questions, one joined line. The title is
 * only a fallback when every field is blank.
 */
internal fun elicitationNotificationDetail(request: ElicitationRequest): String? {
    val questions = request.fields.mapNotNull { field ->
        field.question.trim().takeIf { it.isNotEmpty() }
            ?: field.title.trim().takeIf { it.isNotEmpty() }
    }.distinct()
    if (questions.isNotEmpty()) return questions.joinToString(" / ")
    return request.title.takeIf { it.isNotBlank() }
}

private suspend fun <T> CompletableFuture<T>.awaitCancellable(): T = suspendCancellableCoroutine { continuation ->
    whenComplete { value, error ->
        if (error == null) continuation.resume(value) else continuation.resumeWithException(error)
    }
}
