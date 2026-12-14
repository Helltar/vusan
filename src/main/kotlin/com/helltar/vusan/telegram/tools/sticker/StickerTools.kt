package com.helltar.vusan.telegram.tools.sticker

import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.suspendToolGuard
import kotlin.time.Duration.Companion.minutes

class StickerTools(
    private val catalog: StickerCatalog,
    private val context: RequestContext,
    private val outbox: BotOutbox,
) : ToolSet {

    private var sentThisTurn = false

    @Tool(StickerToolDescriptions.SEARCH_STICKERS, readOnly = true)
    suspend fun searchStickers(
        @Arg(StickerToolDescriptions.SEARCH_QUERY)
        query: String,
        @Arg(StickerToolDescriptions.MAX_RESULTS)
        maxResults: Int = DEFAULT_SEARCH_RESULTS,
    ): String = suspendToolGuard {
        val cleanedQuery = query.requireToolText("query", MAX_QUERY_CHARS)
        val matches = catalog.search(context.chatRef, cleanedQuery, maxResults.coerceIn(1, MAX_SEARCH_RESULTS))

        if (matches.isEmpty()) {
            return@suspendToolGuard "No stickers matched query=[$cleanedQuery]. Try one short English synonym, " +
                    "then send no sticker if that also misses."
        }

        "Use one of these sticker ids with `sendSticker` if it genuinely fits; otherwise send no sticker:\n" +
                matches.joinToString("\n", transform = StickerEntry::catalogLine)
    }

    @Tool(StickerToolDescriptions.SEND_STICKER)
    suspend fun sendSticker(
        @Arg(StickerToolDescriptions.STICKER_ID)
        id: Long,
    ): String = suspendToolGuard {
        // the description invites a sticker wherever the chat would drop one; this keeps one from following another
        require(!sentThisTurn && !catalog.sentWithin(context.chatRef, MIN_GAP_BETWEEN_STICKERS)) {
            "You sent a sticker into this chat less than ${MIN_GAP_BETWEEN_STICKERS.inWholeMinutes} minutes ago, " +
                    "so none goes out now. Answer in words instead."
        }

        val fileId =
            catalog.fileIdFor(context.chatRef, id)
                ?: return@suspendToolGuard "No sticker id=$id in this chat's catalog. Use an id listed in " +
                        "`<sticker_catalog>` or returned by `searchStickers`."

        outbox.enqueue(BotOutput.Sticker(fileId, catalogId = id))
        sentThisTurn = true

        "Sticker $id queued."
    }

    private companion object {
        const val MAX_QUERY_CHARS = 120
        const val DEFAULT_SEARCH_RESULTS = 8
        const val MAX_SEARCH_RESULTS = 12
        val MIN_GAP_BETWEEN_STICKERS = 10.minutes
    }
}
