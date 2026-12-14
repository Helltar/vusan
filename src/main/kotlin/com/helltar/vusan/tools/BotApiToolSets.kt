package com.helltar.vusan.tools

import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.request.RequestContext

/**
 * The tools that need the Bot API client: resending a file by its `file_id`, a sticker set learned from a
 * chat, the group's own settings and topics. Only `telegram/` holds the client, so it is asked per turn (each
 * set captures that turn's context and outbox) and gates them on what the chat allows, the same gate that
 * decides what it could deliver.
 */
fun interface BotApiToolSets {

    fun of(context: RequestContext, outbox: BotOutbox): List<BotApiToolSet>
}

/** One of those tool sets, and the group it is behind; `null` offers it in every request. */
data class BotApiToolSet(val set: ToolSet, val group: ToolGroup? = null)
