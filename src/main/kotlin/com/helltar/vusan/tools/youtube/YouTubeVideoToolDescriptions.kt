package com.helltar.vusan.tools.youtube

internal object YouTubeVideoToolDescriptions {

    const val DOWNLOAD_VIDEO =
        "Find a video on YouTube and send it to the chat as a playable video — with picture, not just sound. " +
                """Use when the user wants to watch something: to download, send, or show a YouTube video — for example "download this video", "send me that YouTube clip", "find a video of a cat playing piano". """ +
                "If the user only wants the song or audio, use `playFullTrack` instead. " +
                "Quality is automatically capped to fit the chat's upload limit."

    const val DOWNLOAD_VIDEO_QUERY =
        "A YouTube search query (title, topic, or both) or a direct YouTube URL. " +
                "Examples: `cat playing piano`, `SpaceX Starship launch`, `https://www.youtube.com/watch?v=dQw4w9WgXcQ`."

    const val SEND =
        "`true`, the default, sends it; `false` keeps it under its label for a later call instead."

    const val SPOILER =
        "`true` blurs it until tapped, for a reveal, a punchline or what the user asked to hide."
}
