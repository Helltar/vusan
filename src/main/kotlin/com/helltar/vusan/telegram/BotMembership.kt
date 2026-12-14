package com.helltar.vusan.telegram

import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.scheduler.TaskScheduler
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMember
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMemberBanned
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMemberLeft
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMemberRestricted
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMemberUpdated

private val log = KotlinLogging.logger("BotMembership")

// whether the bot can still write here at all. `restricted` must be read, not matched: it ranges from "cannot
// send photos" to "cannot send anything", and only the latter makes a task here pointless.
internal fun ChatMember.allowsPosting(): Boolean = when (this) {
    is ChatMemberLeft, is ChatMemberBanned -> false
    is ChatMemberRestricted -> isMember == true && canSendMessages == true
    else -> true
}

internal suspend fun CoroutineScope.handleBotMembership(scheduler: TaskScheduler, membership: ChatMemberUpdated) {
    val status = membership.newChatMember
    val chat = ChatRef(membership.chat.id)

    // apply changes in update order. private notices can wait without holding the update loop.
    runCatching { scheduler.chatPostingChanged(chat, status.allowsPosting()) }
        .onFailure { error ->
            error.rethrowIfCancellation()
            log.error(error) { "failed to update posting access for chat=[$chat] status=[${status.status}]" }
        }
        .onSuccess { paused ->
            if (paused.isNotEmpty()) launch { scheduler.notifyPausedTasks(paused) }
        }
}
