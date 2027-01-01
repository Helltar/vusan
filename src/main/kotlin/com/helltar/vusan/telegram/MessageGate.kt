package com.helltar.vusan.telegram

import com.helltar.vusan.addressing.AmbientAddressing
import com.helltar.vusan.agent.AgentRunner
import com.helltar.vusan.agent.ChatFloor
import com.helltar.vusan.request.AccessPolicy
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.telegram.inbound.ambientCandidateOrNull
import com.helltar.vusan.telegram.inbound.forumTopicIdOrNull
import com.helltar.vusan.telegram.inbound.isEphemeral
import com.helltar.vusan.telegram.inbound.logDenied
import com.helltar.vusan.telegram.inbound.senderIdOrNull
import com.helltar.vusan.telegram.inbound.shouldHandle
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import org.telegram.telegrambots.meta.api.objects.message.Message

/** How a message became the bot's to answer: called outright, or judged by ambient addressing. */
internal enum class Acceptance(val ambient: Boolean) {
    ADDRESSED(ambient = false),
    AMBIENT(ambient = true),
}

/**
 * Whether a message is the bot's to answer, asked in one place: the allowlist, whether it calls the bot or
 * ambient addressing judges it meant for it, whether the sender has had the floor too long, and the claim
 * that gives each message one turn however often telegram delivers it.
 */
internal class MessageGate(
    private val accessPolicy: AccessPolicy,
    private val floor: ChatFloor,
    // answers untagged group messages that are meant for the bot anyway; `null` is off.
    private val ambient: AmbientAddressing?,
    private val agent: AgentRunner,
    private val botProfile: BotProfile,
) {

    private val answeredMessages = AnsweredMessages(ANSWERED_MEMORY)

    // runs on the polling loop ahead of everything else: a chat outside the allowlist must not cost a
    // transcript row, a sticker lookup, an album buffer or a coroutine. every path into [accepts] is
    // behind it.
    fun passesAllowlist(message: Message): Boolean {
        val chat = ChatRef(message.chatId)
        if (accessPolicy.allows(chat, message.senderRefOrNull())) return true

        // log only messages aimed at the bot, not all the chat traffic it sees.
        if (shouldHandle(message, botProfile.userId, botProfile.usernames))
            message.logDenied(accessPolicy.denialReason(chat, message.senderRefOrNull()))

        return false
    }

    // the single gate for every dispatched message, so it also claims the message for its one turn.
    fun accepts(message: Message, captionSource: Message = message): Boolean =
        shouldHandle(message, botProfile.userId, botProfile.usernames, captionSource) && message.claimForTurn()

    // the gate for an agent turn: a person the floor has closed on gets silence, before anything is
    // transcribed or downloaded.
    fun acceptsForTurn(message: Message): Boolean =
        shouldHandle(message, botProfile.userId, botProfile.usernames) && !message.isFloorClosed() && message.claimForTurn()

    // the gate for paths an untagged message may also take; `null` means stay out. ambient addressing runs
    // only after everything that calls the bot outright has said no, so it can add answers but never remove
    // one, and costs nothing on messages answered today.
    suspend fun acceptance(message: Message, captionSource: Message = message): Acceptance? {
        val acceptance =
            when {
                shouldHandle(message, botProfile.userId, botProfile.usernames, captionSource) -> Acceptance.ADDRESSED
                message.isAmbientlyAddressed(captionSource) -> Acceptance.AMBIENT
                else -> return null
            }

        return acceptance.takeIf { !message.isFloorClosed() && message.claimForTurn() }
    }

    /** Whether [message] had its turn already, and is here as a redelivery. */
    fun isAnswered(message: Message): Boolean =
        answeredMessages.isAnswered(message.chatId, message.messageId, Instant.now())

    /** Claims [parts] answered along with the message they were joined to, so a redelivery of any starts nothing. */
    fun claimJoined(parts: List<Message>) {
        parts.forEach { answeredMessages.markAnswered(it.chatId, it.messageId, Instant.now()) }
    }

    private suspend fun Message.isAmbientlyAddressed(captionSource: Message): Boolean {
        val addressing = ambient ?: return false
        val sender = senderIdOrNull() ?: return false
        // the floor is closed either way, so the classifier is not paid for.
        if (floor.isClosed(ChatRef(chatId), forumTopicIdOrNull, UserRef(sender))) return false

        val waiting = agent.hasTurnUnderWay(conversationScopeOf(sender))
        val candidate = ambientCandidateOrNull(captionSource, authorWaiting = waiting) ?: return false

        return addressing.isAddressed(candidate)
    }

    // asked before the claim: the runner would refuse the turn anyway, and here nothing is transcribed or
    // downloaded and no typing indicator opens. keyed on the sender, as the turn would be.
    private fun Message.isFloorClosed(): Boolean {
        val sender = senderIdOrNull() ?: return false
        val closed = floor.isClosed(ChatRef(chatId), forumTopicIdOrNull, UserRef(sender))

        if (closed) log.info { "floor closed: left unanswered, chat=$chatId user=$sender msg=$messageId" }

        return closed
    }

    private fun Message.claimForTurn(): Boolean {
        // otherwise an edit looks like a new message in the log. after the addressing check (an edit nobody
        // aimed at the bot starts nothing) and before the claim, so a refused duplicate is labeled.
        if (editDate != null) log.info { "edit reaches the agent: chat=$chatId msg=$messageId" }

        // telegram delivers one message more than once, as an edit and as a redelivery under a fresh update
        // id that the session's duplicate filter misses; a second turn would repeat an answer. an ephemeral
        // command has no message id to claim, and its own id is reused once it expires.
        if (isEphemeral) return true

        if (!answeredMessages.markAnswered(chatId, messageId, Instant.now())) {
            log.warn { "skipping a message already answered: chat=$chatId msg=$messageId" }
            return false
        }

        return true
    }

    private companion object {
        // telegram redelivers messages and holds an undelivered update for 24 hours, so the memory outlives
        // that.
        val ANSWERED_MEMORY = 24.hours

        val log = KotlinLogging.logger {}
    }
}
