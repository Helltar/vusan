package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.telegram.inbound.language
import com.helltar.vusan.telegram.inbound.senderIdOrNull
import org.telegram.telegrambots.meta.api.objects.message.Message

/** The answer to a turn [message] started, as `AgentTurns` sends it. */
internal suspend fun TelegramDelivery.send(message: Message, result: AgentResult) =
    answer(result, message.destination, message.messageId, message.senderIdOrNull(), Messages.of(message.language))
