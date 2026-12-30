package com.helltar.vusan.tools.youtube

internal object YouTubeMusicToolDescriptions {

    const val PLAY_FULL_TRACK =
        "Find a song on YouTube and send it to the chat as an audio file — audio only, no picture. " +
                """Use when the user wants to listen to music: to play, download, or send a track — for example "play Imagine Dragons Believer", "play the full song", "send me the audio of ...". """ +
                "If the user wants to watch the clip (anything visual), use `downloadVideo` instead."

    const val PLAY_FULL_TRACK_QUERY =
        "Song title, artist, or both, or a direct YouTube URL. " +
                "Examples: `Imagine Dragons Believer`, `Bohemian Rhapsody Queen`, `Daft Punk One More Time`."

    const val SEND =
        "`true`, the default, sends it; `false` keeps it under its label for a later call instead."
}
