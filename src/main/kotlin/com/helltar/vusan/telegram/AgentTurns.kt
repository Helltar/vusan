package com.helltar.vusan.telegram

import com.helltar.vusan.common.FileMemory
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.agent.AgentRequest
import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.agent.AgentRunner
import com.helltar.vusan.agent.TurnInput
import com.helltar.vusan.llm.FallbackInUse
import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.request.Language
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.ChatProfile
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.telegram.callback.InlineChoiceHandler
import com.helltar.vusan.telegram.callback.InlineChoiceSelection
import com.helltar.vusan.telegram.delivery.TelegramDelivery
import com.helltar.vusan.telegram.inbound.senderIdOrNull
import com.helltar.vusan.telegram.delivery.destination
import com.helltar.vusan.telegram.inbound.VoiceTranscriber
import com.helltar.vusan.telegram.inbound.canLoadChatDescription
import com.helltar.vusan.telegram.inbound.language
import com.helltar.vusan.telegram.inbound.quotedFragmentOrNull
import com.helltar.vusan.telegram.inbound.repliedAttachedFileOrNull
import com.helltar.vusan.telegram.inbound.replyAuthorIdOrNull
import com.helltar.vusan.telegram.inbound.repliedAudioOrNull
import com.helltar.vusan.telegram.inbound.toReplySummary
import com.helltar.vusan.telegram.inbound.AudioInput
import com.helltar.vusan.telegram.inbound.VoiceTranscriptionResult
import com.helltar.vusan.telegram.inbound.replyToMessageIdOrNull
import com.helltar.vusan.telegram.inbound.toChatContext
import com.helltar.vusan.telegram.inbound.toSenderContext
import com.helltar.vusan.telegram.inbound.writtenAt
import com.helltar.vusan.tools.ToolGroup
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.telegram.telegrambots.meta.api.objects.User
import org.telegram.telegrambots.meta.api.objects.chat.Chat
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.generics.TelegramClient

/**
 * One agent turn from a normalized telegram input to the answer in the chat. `TelegramBotRunner` decides what
 * an update means and builds the prompt; the reply context, `AgentRequest`, progress, parked choice
 * attachment, delivery and fallback happen here, whether the turn came from a message or a button.
 */
internal class AgentTurns(
    private val client: TelegramClient,
    private val agent: AgentRunner,
    private val delivery: TelegramDelivery,
    private val inlineChoices: InlineChoiceHandler,
    private val chatProfiles: ChatProfiles,
    private val voiceTranscriber: VoiceTranscriber?,
    // shared with the scheduler: every turn's files are in one heap
    private val fileMemory: FileMemory,
    private val fallbackInUse: () -> FallbackInUse? = { null },
    private val icons: InterfaceIcons,
) {

    /**
     * Runs the turn [message] asks for. [listen] reads a [body] that takes time to read, a voice message
     * transcribed, and answers `null` once it told the person why there is nothing to run; the turn is in the
     * conversation's line by then.
     */
    suspend fun dispatchToAgent(
        message: Message,
        body: TurnInput.Body,
        botProfile: BotProfile,
        inputKind: String,
        loadRepliedAttachment: Boolean = true,
        attachedFiles: List<AttachedFile> = emptyList(),
        ambient: Boolean = false,
        listen: (suspend () -> TurnInput.Body?)? = null,
    ) {
        // every reply describes what it answers, the bot's own messages included: history is per person and
        // chat, so in a group the message is missing from the replier's history whenever it was written for
        // someone else.
        val replySummary = message.toReplySummary(botProfile.userId)
        val quotedFragment = message.quotedFragmentOrNull()
        val repliedAudio = message.repliedAudioOrNull()?.takeIf { replySummary != null && voiceTranscriber != null }

        val listenToAll: (suspend () -> TurnInput?)? =
            if (listen == null && repliedAudio == null)
                null
            else
                suspend {
                    (if (listen == null) body else listen())?.let { heard ->
                        TurnInput.Said(heard, replySummary?.copy(transcript = repliedAudio?.let { transcribeReplied(it) }), quotedFragment)
                    }
                }

        // the file travels too, since no history carries bytes: otherwise "edit this" on a picture the bot
        // drew has nothing to work on.
        val effectiveAttachedFiles =
            attachedFiles.ifEmpty {
                listOfNotNull(if (loadRepliedAttachment) message.repliedAttachedFileOrNull(client) else null)
            }

        handleAgentMessage(
            message = message,
            input = TurnInput.Said(body, replySummary, quotedFragment),
            attachedFiles = effectiveAttachedFiles,
            // a reaction may only land on someone else's message, so this is narrower than the context above.
            replyToMessageId =
                message.replyToMessageIdOrNull()
                    ?.takeIf { message.replyAuthorIdOrNull() != botProfile.userId },
            inputKind = inputKind,
            ambient = ambient,
            listen = listenToAll,
        )
    }

    private suspend fun transcribeReplied(audio: AudioInput): String? =
        (voiceTranscriber?.transcribe(client, audio) as? VoiceTranscriptionResult.Success)?.text

    private suspend fun handleAgentMessage(
        message: Message,
        input: TurnInput,
        attachedFiles: List<AttachedFile>,
        replyToMessageId: Int?,
        inputKind: String,
        ambient: Boolean,
        listen: (suspend () -> TurnInput?)?,
    ) {
        val sender =
            message.from ?: run {
                log.warn { "skipping $inputKind message without sender user (chat=${message.chatId})" }
                return
            }

        val request =
            AgentRequest(
                context =
                    RequestContext(
                        chat = message.toChatContext(chatProfile(message)),
                        sender = sender.toSenderContext(),
                        messageId = message.messageId,
                        replyToMessageId = replyToMessageId,
                        attachedFiles = attachedFiles,
                        language = message.language,
                        ambient = ambient,
                        writtenAt = message.writtenAt,
                    ),
                input = input,
            )

        runAgentTurn(
            request = request,
            inputKind = inputKind,
            pressed = false,
            listen = listen,
            // a message joining the person's queue, or in a slow-mode chat where activities open no bubble,
            // has nothing else to show it was heard
            acknowledge =
                agent.hasTurnUnderWay(request.context.scope) || request.context.chat.capabilities.slowModeSeconds > 0,
            deliver = { result ->
                delivery.answer(result, message.destination, message.messageId, message.senderIdOrNull(), Messages.of(message.language))
            },
            reply = { text -> delivery.sendReply(message, text) },
        )
    }

    suspend fun dispatchSelection(
        message: Message,
        user: User,
        selection: InlineChoiceSelection,
        messages: Messages,
    ) {
        val input = TurnInput.Choice(selection.question, selection.option)
        val attachedFile = inlineChoices.parkedAttachment(message.chatId, user.id, selection.originMessageId)

        // the selection continues the user's exchange, so the turn runs as if from that message: reactions
        // land on it and tasks scheduled here anchor to it.
        val request =
            AgentRequest(
                context =
                    RequestContext(
                        chat = message.toChatContext(chatProfile(message)),
                        sender = user.toSenderContext(),
                        messageId = selection.originMessageId,
                        attachedFiles = listOfNotNull(attachedFile),
                        language = Language.ofText("${selection.question}\n${selection.option}", Language.fromCode(user.languageCode)),
                    ),
                input = input,
            )

        runAgentTurn(
            request = request,
            inputKind = "inline choice",
            pressed = true,
            deliver = { result ->
                // the question carries the buttons; the answer goes under the message the exchange started from
                delivery.answer(result, message.destination, selection.originMessageId ?: message.messageId, user.id, messages)
            },
            reply = { text -> delivery.sendReply(message, text, selection.originMessageId) },
        )
    }

    /**
     * A press inside an `agent` widget: a turn as [user], run as if from the widget's message, so the answer
     * hangs under it and anything scheduled anchors to it.
     */
    suspend fun dispatchWidgetRequest(chat: Chat, user: User, widget: WidgetRecord, data: String) {
        val input = TurnInput.WidgetPress(widget.messageId, widget.caption, data, widget.chatData, widget.publicData)
        val target = Destination(ChatRef(chat.id), widget.threadId)
        val language = Language.fromCode(user.languageCode)
        val profile = if (chat.isUserChat) ChatProfile.NONE else chatProfiles.of(chat.id)

        val request =
            AgentRequest(
                context =
                    RequestContext(
                        chat = chat.toChatContext(profile, widget.threadId),
                        sender = user.toSenderContext(),
                        messageId = widget.messageId,
                        language = language,
                    ),
                input = input,
                // the answer is a new state, which nothing outside the group can write
                toolGroups = setOf(ToolGroup.WIDGETS),
            )

        runAgentTurn(
            request = request,
            inputKind = "widget request",
            pressed = true,
            deliver = { result -> delivery.answer(result, target, widget.messageId, user.id, Messages.of(language)) },
            reply = { text -> delivery.reply(target, widget.messageId, text) },
        )
    }

    private suspend fun runAgentTurn(
        request: AgentRequest,
        inputKind: String,
        pressed: Boolean,
        deliver: suspend (AgentResult) -> Unit,
        reply: suspend (text: String) -> Unit,
        acknowledge: Boolean = false,
        // what is still to be read of the request, a voice message; only a message has any
        listen: (suspend () -> TurnInput?)? = null,
    ) {
        val context = request.context

        log.info {
            buildString {
                append("incoming $inputKind: chat=${context.chat.id} user=${context.sender.id}")
                context.messageId?.let { append(" msg=$it") }
                context.sender.username?.let { append(" username=[$it]") }
                context.sender.displayName?.let { append(" name=[$it]") }
                context.replyToMessageId?.let { append(" replyTo=$it") }
                context.attachedFile?.let { append(" attachedFile=[${it.name}]") }
                if (context.ambient) append(" ambient=[true]")
                append(" text=[${request.input.historyEntry(context.attachedFiles, sandbox = false).collapseWhitespaceAndCap(LOG_PROMPT_MAX_CHARS).orEmpty()}]")
            }
        }

        try {
            fileMemory.forTurn {
                // the setter lets the indicator follow the running tool, the status lets a tool say what the turn
                // is about to do; delivery then shows its own per-item action.
                val result =
                    client.withLiveProgress(
                        request = request,
                        fallbackInUse = fallbackInUse,
                        onPosted = { text -> delivery.recordPostedMidTurn(context, text) },
                        acknowledge = acknowledge,
                        icons = icons,
                    ) { setActivity, status ->
                        if (pressed)
                            agent.handlePress(request, setActivity, status)
                        else
                            agent.handle(request, setActivity, status) { waiting ->
                                if (listen == null) waiting else listen()?.let { waiting.copy(input = it) }?.also { it.logHeard() }
                            }
                    }

                // a question with buttons ends the turn unanswered, so its subject must outlive it
                val question = result.outputs.firstOrNull { it.output is BotOutput.InlineChoice }

                inlineChoices.parkAttachment(
                    // where the button will be pressed: a private chat's id is its person's own
                    chatId = if (question?.toPrivate == true) context.user.id else context.chatRef.id,
                    userId = context.user.id,
                    originMessageId = (question?.output as? BotOutput.InlineChoice)?.originMessageId,
                    file = context.attachedFile?.takeIf { question != null },
                )

                deliver(result)
            }
        } catch (error: Throwable) {
            // `/stop` cancels this job wherever it is. the live status closes itself, so only the chat notice
            // is left, under NonCancellable since the coroutine is already leaving. a stop reaches the turn
            // alone, so a canceled caller means the whole bot is going down, which nobody asked for.
            if (error is CancellationException) {
                val messages = Messages.of(context.language)
                val stoppedByPerson = currentCoroutineContext().isActive

                // nobody was promised an answer to an untagged message
                if (!stoppedByPerson && context.ambient) throw error

                withContext(NonCancellable) {
                    runCatching {
                        reply(if (stoppedByPerson) messages.turnStoppedNotice else messages.turnInterruptedNotice)
                    }.onFailure { stopError ->
                        log.warn(stopError) {
                            "failed to report a stopped turn for chat=${context.chat.id} user=${context.sender.id}"
                        }
                    }
                }

                throw error
            }

            log.error(error) {
                "telegram $inputKind handling failed for chat=${context.chat.id} user=${context.sender.id}"
            }

            runCatching { reply(Messages.of(context.language).fallbackErrorReply) }
                .onFailure { replyError ->
                    replyError.rethrowIfCancellation()
                    log.warn(replyError) {
                        "failed to send fallback error reply for chat=${context.chat.id} user=${context.sender.id}"
                    }
                }
        }
    }

    private fun AgentRequest.logHeard() {
        log.info {
            "heard: chat=${context.chat.id} user=${context.sender.id} msg=${context.messageId} " +
                    "text=[${input.historyEntry(context.attachedFiles, sandbox = false).collapseWhitespaceAndCap(LOG_PROMPT_MAX_CHARS).orEmpty()}]"
        }
    }

    // only a group-kind chat has a description or restrictions; elsewhere the lookup would spend two API
    // calls on nothing.
    private suspend fun chatProfile(message: Message): ChatProfile =
        if (message.canLoadChatDescription) chatProfiles.of(message.chatId) else ChatProfile.NONE

    private companion object {
        const val LOG_PROMPT_MAX_CHARS = 300

        val log = KotlinLogging.logger {}
    }
}
