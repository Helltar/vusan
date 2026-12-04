package com.helltar.vusan.telegram.tools

internal object MessageLinkToolDescriptions {

    const val LINK_TO_MESSAGE =
        "Gives a link that opens one message of this group in Telegram, by the number a group log line shows after `message`. " +
                "Use it to point at messages you found when a reply to one is not enough: several places something came up, or a link inside a recap. " +
                "Put the links into your answer; they open for the group's members."

    const val MESSAGE_ID =
        "The message's number, as a group log line shows it after `message`."
}
