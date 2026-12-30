package com.helltar.vusan.tools.voice

import com.helltar.vusan.tools.voice.VideoNoteTools.Companion.VIDEO_NOTE_MAX_CHARS

internal object VideoNoteToolDescriptions {

    const val SPEAK_AS_VIDEO_NOTE =
        "Speaks the given text aloud and sends it as a round video message — your own face in the circle, with the waveform of your voice moving as you talk. " +
                """Use when the user asks for a round video message, a video note, or a "circle", and for a greeting, a toast, or a punchline that is better watched than read. """ +
                "Prefer `speakWithVoice` when the user only asked to hear something out loud: a voice message plays in the background, while a round video takes over the screen. " +
                "Audio tags follow the rules in `speakWithVoice`. " +
                "Write the spoken words in the language the user spoke, and shorten a text over the limit, the minute a round video may last, yourself before calling. " +
                "Text the user must also read goes through `sendMessage`."

    const val TEXT =
        "The exact words to speak, in natural prose, in the user's language. " +
                "Up to $VIDEO_NOTE_MAX_CHARS characters total, including any audio tags. " +
                "No SSML, no markdown. " +
                "A label (`#4`) or `sandbox:<path>` instead speaks the whole text it names."

    const val SEND =
        "`true`, the default, sends it; `false` keeps it under its label for a later call instead."
}
