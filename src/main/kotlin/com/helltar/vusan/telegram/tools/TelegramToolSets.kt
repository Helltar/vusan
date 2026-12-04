package com.helltar.vusan.telegram.tools

import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.delivery.OutputDelivery
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.request.PlatformLimits
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.telegram.ChatProfiles
import com.helltar.vusan.telegram.WidgetRegistry
import com.helltar.vusan.telegram.tools.chat.ChatPhotoTools
import com.helltar.vusan.telegram.tools.chat.ChatSettingsTools
import com.helltar.vusan.telegram.tools.chat.ForumTopicTools
import com.helltar.vusan.telegram.tools.sticker.StickerCatalog
import com.helltar.vusan.telegram.tools.sticker.StickerTools
import com.helltar.vusan.telegram.tools.widget.WidgetTools
import com.helltar.vusan.tools.PlatformToolSet
import com.helltar.vusan.tools.PlatformToolSets
import com.helltar.vusan.tools.ToolGroup
import org.telegram.telegrambots.meta.generics.TelegramClient

/**
 * What telegram adds to a turn's tools: its own `file_id`, the sticker sets this chat uses, a group's photo,
 * the group settings and forum topics the bot is an admin over, HTML widgets, and links to a supergroup's
 * messages. [stickers] is absent without
 * a vision model, since the catalog only holds described stickers and an undescribed one would be a random pick.
 * Telegram takes a bot's widget in a private chat only so far, so from a group the widget tools send to the
 * person's private chat.
 */
class TelegramToolSets(
    private val client: TelegramClient,
    private val delivery: OutputDelivery,
    private val profiles: ChatProfiles,
    private val widgets: WidgetRegistry,
    private val stickers: StickerCatalog? = null,
    private val limits: PlatformLimits = PlatformLimits.TELEGRAM,
    // where a message's forum topic is read for its link
    private val groupLog: GroupLogRepository? = null,
) : PlatformToolSets {

    override fun of(context: RequestContext, outbox: BotOutbox): List<PlatformToolSet> {
        val chat = context.chat.capabilities

        return buildList {
            // whatever the chat accepts: `send=false` fetches a file for another tool, and a send into a chat
            // refusing documents is answered before anything is fetched
            add(PlatformToolSet(ChatFileTools(client, outbox, limits)))
            if (chat.stickersAndAnimations) stickers?.let { add(PlatformToolSet(StickerTools(it, context, outbox))) }
            if (!context.chat.isPrivate) add(PlatformToolSet(ChatPhotoTools(client, context, outbox), ToolGroup.CHAT_PHOTO))
            if (context.chat.type in LINKABLE_CHAT_TYPES) add(PlatformToolSet(MessageLinkTools(context, groupLog)))
            if (chat.chatInfo) add(PlatformToolSet(ChatSettingsTools(client, profiles, context), ToolGroup.CHAT_SETTINGS))
            if (chat.topics) add(PlatformToolSet(ForumTopicTools(client, delivery, context), ToolGroup.FORUM_TOPICS))
            // from a group the tools refuse until the turn has switched to the person's private chat
            if (chat.photos && context.chat.type != CHANNEL_TYPE)
                add(PlatformToolSet(WidgetTools(client, widgets, context, outbox), ToolGroup.WIDGETS))
        }
    }
}

private const val CHANNEL_TYPE = "channel"
