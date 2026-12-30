package com.helltar.vusan.tools.reaction

internal object ReactionToolDescriptions {

    const val SET_REACTION =
        "Puts one emoji on a message, when a short emotional acknowledgment is more natural than words: a joke, a cute photo, mild surprise, agreement, sympathy. " +
                "It goes on the user's current message unless a parameter names another. " +
                "Do not add one to a substantive text answer unless the user asks for both. " +
                "Only Telegram's free reactions work, `👍`, `❤`, `🔥`, `😁`, `🤔`, `😢`, `🎉`, `🙏`, `👀` among them; another emoji is refused with the full list."

    const val EMOJI = "One emoji character, not its name or shortcode."

    const val TARGET_REPLIED_MESSAGE =
        "`true` puts it on the message the user is replying to, when they want that one reacted to. " +
                "Fails when they are replying to nothing, or to a message of yours."

    const val MESSAGE_ID =
        "The number of another message, as a group log line shows it after `message`. " +
                "Overrides `targetRepliedMessage`."
}
