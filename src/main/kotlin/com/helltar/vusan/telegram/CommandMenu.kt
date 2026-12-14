package com.helltar.vusan.telegram

import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.request.Language
import com.helltar.vusan.i18n.Messages
import io.github.oshai.kotlinlogging.KotlinLogging
import org.telegram.telegrambots.meta.api.methods.commands.SetMyCommands
import org.telegram.telegrambots.meta.api.objects.commands.BotCommand
import org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeAllGroupChats
import org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeAllPrivateChats
import org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeChat
import org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeDefault
import org.telegram.telegrambots.meta.generics.TelegramClient

private val log = KotlinLogging.logger {}

private fun ephemeralCommand(command: String, description: String): BotCommand =
    BotCommand.builder().command(command).description(description).isEphemeral(true).build()

internal const val TASKS_COMMAND = "tasks"
internal const val CLEAR_COMMAND = "clear"
internal const val STOP_COMMAND = "stop"
internal const val SANDBOX_COMMAND = "sandbox"
internal const val FORGET_COMMAND = "forget"

/**
 * Publishes the command menu telegram shows beside the input field, one list per [Language].
 *
 * It is the same list BotFather's `/setcommands` writes, so it is republished on every start and a BotFather
 * edit lasts only until the next one.
 *
 * `/start` is left out on purpose: telegram opens a fresh chat with it anyway. `/sandbox` is listed only
 * where [sandbox] says a server is configured, which is where `TelegramCommands` answers it. `/forget` is the
 * owner's alone, so it is listed only in the private chat of [ownerChatId], where it is answered; nobody else
 * learns it exists.
 */
internal suspend fun TelegramClient.publishCommandMenu(sandbox: Boolean, ownerChatId: Long? = null) {
    Language.entries.forEach { language ->
        val messages = Messages.of(language)

        // the task menu, a clear and the sandbox are personal, so in a group they are ephemeral, seen by that
        // person and the bot alone; clients hide ephemeral commands in private chats, so the private list has
        // them plain. a stop stays in the open on purpose: the chat sees why the bot fell silent.
        fun commands(personal: (String, String) -> BotCommand): List<BotCommand> =
            listOfNotNull(
                personal(TASKS_COMMAND, messages.tasksCommandDescription),
                personal(CLEAR_COMMAND, messages.clearCommandDescription),
                BotCommand(STOP_COMMAND, messages.stopCommandDescription),
                personal(SANDBOX_COMMAND, messages.sandboxCommandDescription).takeIf { sandbox },
            )

        // the list without a language serves everyone whose language has no list of its own
        val languageCode = language.code.takeUnless { language == Language.DEFAULT }
        val plain = commands(::BotCommand)
        val ephemeral = commands(::ephemeralCommand)

        // a private chat reads its own scope before the default, a group its own; the default covers
        // everything else, and one chat's own list comes before all of them
        listOfNotNull(
            BotCommandScopeAllPrivateChats() to plain,
            BotCommandScopeAllGroupChats() to ephemeral,
            BotCommandScopeDefault() to plain,
            ownerChatId?.let { BotCommandScopeChat(it.toString()) to plain + BotCommand(FORGET_COMMAND, messages.forgetCommandDescription) },
        ).forEach { (scope, list) ->
            runCatching {
                api { executeAsync(SetMyCommands.builder().commands(list).scope(scope).languageCode(languageCode).build()) }
            }.onFailure { error ->
                error.rethrowIfCancellation()
                log.warn { "failed to publish the $language command menu for ${scope.type}: ${error.message}" }
            }
        }
    }
}
