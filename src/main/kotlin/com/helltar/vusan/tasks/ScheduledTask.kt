package com.helltar.vusan.tasks

import com.helltar.vusan.delivery.Attribution
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.Standalone
import com.helltar.vusan.request.Language
import com.helltar.vusan.request.ChatContext
import com.helltar.vusan.request.ChatKind
import com.helltar.vusan.request.ChatProfile
import com.helltar.vusan.request.ConversationScope
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.request.SenderContext
import com.helltar.vusan.request.isPerson
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class ScheduledTask(
    val id: Long,
    // whose task and where it fires: a task is both an owner's quota and someone's chat.
    val scope: ConversationScope,
    val prompt: String,
    val title: String?,
    val recurrence: Recurrence,
    val timezone: ZoneId,
    val nextFireAt: Instant,
    val paused: Boolean,
    val creatorMessageId: Int?,
    // the forum topic the task was set up in. the creator message anchors a fire into its topic, but the
    // notices around it, and fires after that message is gone, need this.
    val creatorThreadId: Int?,
    val creatorUsername: String?,
    val creatorDisplayName: String?,
    val chatIsPrivate: Boolean,
    val language: Language,
    // a follow-up the bot set up itself, not one the user asked for.
    val selfInitiated: Boolean = false,
    // a fire's output and the notices about it go to the owner's private chat. the task still belongs to
    // its chat: it runs in that conversation and fires only while that chat admits its owner.
    val deliverPrivately: Boolean = false,
    // a fire in a group notifies its owner: a reminder is for them, while a task posting for the chat need not
    // ping anyone at every fire.
    val pingOwner: Boolean = true,
    // a command run in the owner's sandbox at each slot, ahead of any turn: one that prints nothing starts none.
    val check: String? = null,
)

data class NewScheduledTask(
    val scope: ConversationScope,
    val prompt: String,
    val title: String?,
    val recurrence: Recurrence,
    val timezone: ZoneId,
    val nextFireAt: Instant,
    val creatorMessageId: Int?,
    val creatorThreadId: Int?,
    val creatorUsername: String?,
    val creatorDisplayName: String?,
    val chatIsPrivate: Boolean,
    val language: Language,
    val selfInitiated: Boolean = false,
    val deliverPrivately: Boolean = false,
    val pingOwner: Boolean = true,
    val check: String? = null,
)

private val FIRE_DISPLAY = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

/** User-facing fire time, e.g. `2026-05-30T09:00 Europe/Kyiv`. */
internal fun formatFire(instant: Instant, tz: ZoneId): String =
    "${FIRE_DISPLAY.format(ZonedDateTime.ofInstant(instant, tz))} ${tz.id}"

/**
 * Where a fired task runs, rebuilt from what was stored at creation. With no incoming message there is nothing
 * to answer; what survives is who set it up and where, so the turn can address the person by name. The chat's
 * kind, title, description and permissions are read fresh.
 */
internal fun ScheduledTask.toRequestContext(profile: ChatProfile = ChatProfile.NONE): RequestContext =
    RequestContext(
        chat =
            ChatContext(
                id = scope.chat.id,
                isPrivate = chatIsPrivate,
                kind = profile.kind ?: ChatKind.assumed(chatIsPrivate),
                // the turn runs in the task's topic, so a follow-up it schedules is anchored there too, not
                // in the forum's General.
                threadId = creatorThreadId,
                title = profile.title,
                description = profile.description,
                capabilities = profile.capabilities,
            ),
        sender =
            SenderContext(
                id = scope.user.id,
                displayName = creatorDisplayName,
                username = creatorUsername,
                languageCode = language.code,
                isPerson = scope.user.isPerson,
            ),
        language = language,
    )

/** Where this task's fire, and every notice about it, belongs. */
internal val ScheduledTask.destination: Destination
    get() = Destination(scope.chat, threadId = creatorThreadId)

/**
 * Whose fire this is, as the chat is shown it. A private chat gets nothing, the owner's own included: naming
 * the owner to themselves says nothing. Who they are is passed on, not how to write them; that is telegram
 * markup, which delivery writes.
 *
 * A follow-up and a one-time task answer the message they came from, one notice in its context; a recurring
 * task stands alone from the start, since replying to the same old message at every fire would quote it, and
 * notify its owner, over and over.
 */
internal val ScheduledTask.attribution: Attribution?
    get() =
        if (chatIsPrivate || deliverPrivately)
            null
        else
            Attribution(
                person = scope.user,
                displayName = creatorDisplayName,
                username = creatorUsername,
                anchorMessageId = creatorMessageId.takeIf { selfInitiated || recurrence == Recurrence.Once },
                standalone = if (selfInitiated) Standalone.Mention else Standalone.Tag(id, title, ping = pingOwner),
            )

/** Keeps a future slot, or advances a recurring task past every elapsed slot. */
internal fun ScheduledTask.nextFireAfterResume(now: Instant): Instant? =
    if (nextFireAt.isAfter(now))
        nextFireAt
    else
        recurrence.catchUpAfter(nextFireAt, timezone, now)
