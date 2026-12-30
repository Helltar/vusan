package com.helltar.vusan.delivery

import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.request.Language
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.UserRef

/** How a turn's answer is sent: `telegram/` implements it, so nothing outside that package needs its client. */
interface OutputDelivery {

    /** Sends everything a finished turn produced. */
    suspend fun deliver(delivery: TurnDelivery): DeliveryOutcome

    /**
     * Sends what the bot says on its own: no person to route to and no attribution line. [anchorMessageId] is
     * the message it picks up, if any; the outputs stand alone when that message is gone.
     */
    suspend fun deliverUnprompted(
        destination: Destination,
        outputs: List<BotOutput>,
        anchorMessageId: Int? = null,
    ): DeliveryOutcome

    /** Sends one line of plain text from the bot: no anchor, no formatting fallbacks. */
    suspend fun notify(destination: Destination, text: String): DeliveryOutcome

    /** [notify], into [person]'s private chat. */
    suspend fun notifyPrivately(person: UserRef, text: String): DeliveryOutcome
}

/**
 * One finished turn, addressed. [recipient] is the person, not a private destination: `telegram/` works out
 * which chat that is, if any, and routes an item there only when the turn asked. A private chat that refuses
 * the item is reported, not announced: what to say about it, and where, is the caller's.
 */
data class TurnDelivery(
    val result: AgentResult,
    val destination: Destination,
    val recipient: UserRef,
    val language: Language,
    val attribution: Attribution? = null,
)

/**
 * What became of a send.
 *
 * No `Partial` on purpose: an item refused for its content goes through a fallback chain and may still land
 * in another shape, so delivery cannot honestly report one. What the caller needs is a destination that is
 * *gone* (every later send fails, so a scheduler must stop), a person who cannot be written to privately,
 * and everything else. Do not add a state delivery cannot actually distinguish.
 */
sealed interface DeliveryOutcome {

    /** Delivery ran; individual items may still have been refused for their content. */
    data object Handled : DeliveryOutcome

    /**
     * The destination is gone: the bot was removed, blocked or lost its right to post. [begun] when an item of
     * the answer arrived before that, so it was seen in part.
     */
    data class Unreachable(val begun: Boolean = false) : DeliveryOutcome

    /**
     * The person's private chat takes nothing from the bot: never opened, or blocked. What was meant for it
     * did not arrive; the destination itself still stands.
     */
    data object PrivateChatClosed : DeliveryOutcome

    val isUnreachable: Boolean
        get() = this is Unreachable
}
