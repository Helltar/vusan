package com.helltar.vusan.outbox

import com.helltar.vusan.request.ChatCapabilities

/**
 * Whether this chat would accept [output] at all. `ToolCatalogFactory` keeps refused tools out of the
 * catalog, but a text-first search queues photos and the sandbox sends whatever it is asked, both ungated;
 * this covers those and any later path.
 */
internal fun ChatCapabilities.allows(output: BotOutput): Boolean = when (output) {
    is BotOutput.Photo, is BotOutput.PhotoGroup -> photos
    is BotOutput.Video -> videos
    is BotOutput.Audio, is BotOutput.AudioGroup -> audios
    is BotOutput.Document, is BotOutput.DocumentGroup -> documents
    is BotOutput.Voice -> voiceNotes
    is BotOutput.VideoNote -> videoNotes
    is BotOutput.Quiz, is BotOutput.Poll -> polls
    is BotOutput.Reaction -> reactions
    // telegram checks a widget like a photo
    is BotOutput.Widget, is BotOutput.SharedWidget -> photos
    // telegram groups animations, games and stickers under one permission
    is BotOutput.Animation, is BotOutput.Sticker -> stickersAndAnimations
    // a chat banning every kind of media still takes words
    is BotOutput.Text, is BotOutput.RichMessage, is BotOutput.InlineChoice -> true
}

/** The files this output carries, whole in memory until it is sent. */
internal fun BotOutput.files(): List<ByteArray> = when (this) {
    is BotOutput.Photo -> listOf(bytes)
    is BotOutput.PhotoGroup -> photos.map { it.bytes }
    is BotOutput.Document -> listOf(bytes)
    is BotOutput.DocumentGroup -> documents.map { it.bytes }
    is BotOutput.Audio -> listOf(bytes)
    is BotOutput.AudioGroup -> audios.map { it.bytes }
    is BotOutput.Video -> listOf(bytes)
    is BotOutput.VideoNote -> listOf(bytes)
    is BotOutput.Voice -> listOf(bytes)
    is BotOutput.Animation -> listOfNotNull(bytes)
    is BotOutput.Text, is BotOutput.RichMessage, is BotOutput.InlineChoice, is BotOutput.Quiz, is BotOutput.Poll,
    is BotOutput.Sticker, is BotOutput.Reaction, is BotOutput.Widget, is BotOutput.SharedWidget -> emptyList()
}

/** This kind's name in a message to the model, matching `ChatCapabilities.restrictedKinds`. */
internal fun BotOutput.kindName(): String = when (this) {
    is BotOutput.Photo, is BotOutput.PhotoGroup -> "photos"
    is BotOutput.Video -> "videos"
    is BotOutput.Audio, is BotOutput.AudioGroup -> "audio"
    is BotOutput.Document, is BotOutput.DocumentGroup -> "documents"
    is BotOutput.Voice -> "voice messages"
    is BotOutput.VideoNote -> "video notes"
    is BotOutput.Quiz, is BotOutput.Poll -> "polls"
    is BotOutput.Reaction -> "reactions"
    is BotOutput.Widget, is BotOutput.SharedWidget -> "photos"
    is BotOutput.Animation, is BotOutput.Sticker -> "stickers and GIFs"
    is BotOutput.Text, is BotOutput.RichMessage, is BotOutput.InlineChoice -> "text"
}
