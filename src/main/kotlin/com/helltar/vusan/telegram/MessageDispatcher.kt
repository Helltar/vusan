package com.helltar.vusan.telegram

import com.helltar.vusan.agent.ANIMATION_ONLY_PROMPT
import com.helltar.vusan.agent.MEDIA_ONLY_PROMPT
import com.helltar.vusan.agent.MENTION_ONLY_PROMPT
import com.helltar.vusan.agent.TurnInput
import com.helltar.vusan.agent.VIDEO_NOTE_ONLY_PROMPT
import com.helltar.vusan.common.limitTo
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.telegram.delivery.TelegramDelivery
import com.helltar.vusan.telegram.inbound.AudioInput
import com.helltar.vusan.telegram.inbound.MessageText
import com.helltar.vusan.telegram.inbound.VoiceTranscriber
import com.helltar.vusan.telegram.inbound.VoiceTranscriptionResult
import com.helltar.vusan.telegram.inbound.captionedPartOrNull
import com.helltar.vusan.telegram.inbound.isEphemeral
import com.helltar.vusan.telegram.inbound.language
import com.helltar.vusan.telegram.inbound.leadingBotCommandOrNull
import com.helltar.vusan.telegram.inbound.logIncoming
import com.helltar.vusan.telegram.inbound.messageTextOrNull
import com.helltar.vusan.telegram.inbound.sanitizeUserText
import com.helltar.vusan.telegram.inbound.senderIdOrNull
import com.helltar.vusan.telegram.inbound.shouldHandle
import com.helltar.vusan.telegram.inbound.toAttachedFileOrNull
import com.helltar.vusan.telegram.inbound.toAudioInput
import com.helltar.vusan.telegram.inbound.toRichMarkdown
import com.helltar.vusan.telegram.inbound.toTurnBody
import io.github.oshai.kotlinlogging.KotlinLogging
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.generics.TelegramClient

/**
 * What an accepted message says, by kind (text, a run of lines, voice, a rich message, a sticker, media, an
 * album), turned into the prompt its turn starts from. Whether the message is the bot's to answer is the
 * [MessageGate]'s, asked here before anything is transcribed or downloaded.
 */
internal class MessageDispatcher(
    private val client: TelegramClient,
    private val delivery: TelegramDelivery,
    private val gate: MessageGate,
    private val turns: AgentTurns,
    private val commands: TelegramCommands,
    private val voiceTranscriber: VoiceTranscriber?,
) {

    suspend fun dispatch(message: Message, profile: BotProfile) {
        message.logIncoming()

        // a reply to an ephemeral answer is ephemeral too, but the agent answers in the open: only the task
        // menu is private, anything else is asked to be said aloud.
        if (message.isEphemeral && message.messageTextOrNull()?.leadingBotCommandOrNull() == null) {
            runCatching { delivery.sendForSenderOnly(message, Messages.of(message.language).ephemeralChatReply) }
                .onFailure { error ->
                    error.rethrowIfCancellation()
                    log.warn { "could not answer an ephemeral message in chat=${message.chatId}: ${error.message}" }
                }

            return
        }

        when {
            message.text != null -> dispatchText(message, profile)
            message.richMessage != null -> handleRichMessageUpdate(message, profile)
            message.sticker != null -> handleStickerUpdate(message, profile)
            message.voice != null -> handleTranscribableUpdate(message, message.voice.toAudioInput(), profile, "voice")
            message.audio != null -> handleTranscribableUpdate(message, message.audio.toAudioInput(), profile, "audio")
            // GIFs carry both `animation` and `document`, so animation wins.
            message.animation != null ->
                handleMediaUpdate(message, profile, inputKind = "animation", noCaptionPrompt = ANIMATION_ONLY_PROMPT)

            !message.photo.isNullOrEmpty() -> handleMediaUpdate(message, profile, inputKind = "photo")
            message.video != null -> handleMediaUpdate(message, profile, inputKind = "video")

            message.videoNote != null ->
                handleMediaUpdate(message, profile, inputKind = "video note", noCaptionPrompt = VIDEO_NOTE_ONLY_PROMPT)

            message.document != null -> handleMediaUpdate(message, profile, inputKind = "document")
            else -> Unit
        }
    }

    private suspend fun dispatchText(message: Message, profile: BotProfile) {
        val content = message.messageTextOrNull() ?: return
        val command = content.leadingBotCommandOrNull()

        when {
            command == null -> handleTextUpdate(message, content, profile)
            commands.recognizes(command, profile) -> if (gate.accepts(message)) commands.handle(command, message)
            // no command of this deployment, so it is a message like any other; one for another bot is not, and
            // the agent answers in the open, which nobody asked of an ephemeral one
            !message.isEphemeral && commands.isForThisBot(command, profile) -> handleTextUpdate(message, content, profile)
        }
    }

    // plain texts one person sent in a row (a message split at the length cap, a thought typed in pieces) are
    // answered as one, under the last. addressing reads the first part that calls the bot, and the parts
    // before the anchor are claimed with it, so a redelivery of any starts nothing. one that comes in just ahead
    // of a new line is left out, or what it asked would be done again.
    suspend fun handleTextBatch(batch: List<Message>, botProfile: BotProfile) {
        val parts = batch.filterNot(gate::isAnswered)
        val anchor = parts.lastOrNull() ?: return
        val addressedPart = parts.firstOrNull { shouldHandle(it, botProfile.userId, botProfile.usernames) } ?: anchor
        val acceptance = gate.acceptance(anchor, captionSource = addressedPart) ?: return

        gate.claimJoined(parts.dropLast(1))

        val userText =
            parts.mapNotNull { it.messageTextOrNull() }
                .joinToString("\n") { sanitizeUserText(it, botProfile.userId, botProfile.usernames) }
                .trim()
                .ifBlank { MENTION_ONLY_PROMPT }

        log.info { "${parts.size} lines answered as one: chat=${anchor.chatId} msgs=${parts.map { it.messageId }}" }

        turns.dispatchToAgent(anchor, TurnInput.Body.Text(userText), botProfile, inputKind = "text batch", ambient = acceptance.ambient)
    }

    private suspend fun handleTextUpdate(message: Message, content: MessageText, botProfile: BotProfile) {
        val acceptance = gate.acceptance(message) ?: return

        val userText =
            sanitizeUserText(content, botProfile.userId, botProfile.usernames)
                .ifBlank { MENTION_ONLY_PROMPT }

        turns.dispatchToAgent(message, TurnInput.Body.Text(userText), botProfile, inputKind = "text", ambient = acceptance.ambient)
    }

    private suspend fun handleTranscribableUpdate(
        message: Message,
        audioInput: AudioInput,
        botProfile: BotProfile,
        inputKind: String,
    ) {
        if (!gate.acceptsForTurn(message)) return

        val caption =
            message.messageTextOrNull()
                ?.let { sanitizeUserText(it, botProfile.userId, botProfile.usernames) }
                .orEmpty()

        handleTranscribedAudio(
            message = message,
            audioInput = audioInput,
            caption = caption,
            botProfile = botProfile,
            inputKind = inputKind,
        )
    }

    private suspend fun handleTranscribedAudio(
        message: Message,
        audioInput: AudioInput,
        caption: String,
        botProfile: BotProfile,
        inputKind: String,
    ) {
        val transcriber = voiceTranscriber

        // the message is already claimed, so tell the person instead of staying silent.
        if (transcriber == null) {
            log.info { "$inputKind message cannot be heard: STT not configured (chat=${message.chatId} user=${message.senderIdOrNull()})" }
            delivery.sendReply(message, Messages.of(message.language).voiceUnsupportedReply)

            return
        }

        turns.dispatchToAgent(message, TurnInput.Body.Transcript(caption, transcript = ""), botProfile, inputKind = inputKind) {
            transcriptOrNull(transcriber, message, audioInput, inputKind)?.let { TurnInput.Body.Transcript(caption, it) }
        }
    }

    // what the message says, or `null` once the person was told why it cannot be heard
    private suspend fun transcriptOrNull(transcriber: VoiceTranscriber, message: Message, audioInput: AudioInput, inputKind: String): String? {
        val messages = Messages.of(message.language)

        val problem =
            when (val result = transcriber.transcribe(client, audioInput)) {
                is VoiceTranscriptionResult.Success -> return result.text
                is VoiceTranscriptionResult.TooLong -> messages.voiceTooLongReply(result.durationSeconds, result.maxSeconds)
                is VoiceTranscriptionResult.Failed -> messages.voiceTranscriptionFailedReply

                is VoiceTranscriptionResult.Empty -> {
                    log.info { "$inputKind transcription empty (chat=${message.chatId}): ${result.reason}" }
                    messages.voiceEmptyReply
                }
            }

        delivery.sendReply(message, problem)

        return null
    }

    // a rich message has no `text`; the agent gets its flattened markdown.
    private suspend fun handleRichMessageUpdate(message: Message, botProfile: BotProfile) {
        if (!gate.acceptsForTurn(message)) return

        val markdown = message.richMessage.toRichMarkdown().limitTo(MAX_RICH_MESSAGE_CHARS)
        if (markdown.isBlank()) return

        turns.dispatchToAgent(
            message,
            TurnInput.Body.RichMessage(markdown),
            botProfile,
            inputKind = "rich message",
        )
    }

    private suspend fun handleStickerUpdate(message: Message, botProfile: BotProfile) {
        if (!gate.acceptsForTurn(message)) return
        turns.dispatchToAgent(message, message.sticker.toTurnBody(), botProfile, inputKind = "sticker", loadRepliedAttachment = false)
    }

    private suspend fun handleMediaUpdate(
        message: Message,
        botProfile: BotProfile,
        inputKind: String,
        noCaptionPrompt: String = MEDIA_ONLY_PROMPT,
    ) {
        val acceptance = gate.acceptance(message) ?: return

        val caption =
            message.messageTextOrNull()
                ?.let { sanitizeUserText(it, botProfile.userId, botProfile.usernames) }
                .orEmpty()
                .ifBlank { noCaptionPrompt }

        turns.dispatchToAgent(
            message,
            TurnInput.Body.Text(caption),
            botProfile,
            inputKind = inputKind,
            attachedFiles = listOfNotNull(message.toAttachedFileOrNull(client)),
            ambient = acceptance.ambient,
        )
    }

    // every inspectable item travels with the turn, but only image editing takes them all; the model is told
    // which tools see the rest so it does not claim to have looked at every item.
    suspend fun handleGalleryUpdate(parts: List<Message>, botProfile: BotProfile) {
        val anchor = parts.first()
        val captionedPart = parts.captionedPartOrNull()

        val acceptance = gate.acceptance(anchor, captionSource = captionedPart ?: anchor) ?: return

        val photoCount = parts.count { !it.photo.isNullOrEmpty() }
        val videoCount = parts.count { it.video != null || it.animation != null }
        val attachedFiles = parts.mapNotNull { it.toAttachedFileOrNull(client) }

        val caption =
            captionedPart?.messageTextOrNull()
                ?.let { sanitizeUserText(it, botProfile.userId, botProfile.usernames) }
                .orEmpty()
                .ifBlank { MEDIA_ONLY_PROMPT }

        turns.dispatchToAgent(
            anchor,
            TurnInput.Body.Album(parts.size, photoCount, videoCount, caption),
            botProfile,
            inputKind = "gallery",
            attachedFiles = attachedFiles,
            ambient = acceptance.ambient,
        )
    }

    private companion object {
        // a rich message may carry 32768 characters (plain text: 4096), plus markup from flattening, and is
        // the only inbound content without a telegram-side cap.
        const val MAX_RICH_MESSAGE_CHARS = 8_192

        val log = KotlinLogging.logger {}
    }
}
