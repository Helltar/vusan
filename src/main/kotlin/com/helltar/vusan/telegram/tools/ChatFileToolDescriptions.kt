package com.helltar.vusan.telegram.tools

internal object ChatFileToolDescriptions {

    const val SEND_CHAT_FILE =
        "Sends a file that is already in this chat back into it as a Telegram document, named by the `file_id` that `<reply_context>` gives for the message the user replies to. " +
                "Use when the user asks to download, save, or get the file behind a sticker, photo, GIF, video, voice message, audio track, or document, for example `download this sticker` in a reply to one. " +
                "The stored bytes are sent unchanged, so a sticker arrives as `.webp` (`.tgs` or `.webm` when it is animated) and a photo as the `.jpg` Telegram kept. " +
                "Telegram caps the size of a file it serves a bot; a larger one is reported back to you, with the limit, instead of being sent. " +
                "Use `downloadFile` for an `http` or `https` link and `sendFile` for text you wrote yourself, both from the `file_transfers` group."

    const val CHAT_FILE_ID =
        "The `file_id`, copied exactly from the `file_id` line in `<reply_context>`; when the user did not reply to the file, ask them to. " +
                "A `file_unique_id` cannot be downloaded, and a guessed or remembered id never works."

    const val CHAT_FILENAME =
        "File name including extension, for example `sticker.webp` or `photo.jpg`. " +
                "Leave empty to keep the name Telegram reports; a name given without an extension takes Telegram's own."

    const val CHAT_SEND =
        "`true`, the default, sends it; `false` keeps it under its label for a later call instead."
}
