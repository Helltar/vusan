package com.helltar.vusan.tools.voice

import com.helltar.vusan.tools.voice.VoiceTools.Companion.VOICE_TOOLS_MAX_CHARS

internal object VoiceToolDescriptions {

    // the round video message points here: both speak through the same model, and one load brings both
    private const val AUDIO_TAG_RULES =
        "By default, send plain prose with NO audio tags — the default voice already sounds natural and unwanted tags make it theatrical. " +
                """Add audio tags in square brackets only when the user explicitly directs the delivery: asks for a manner ("say it quietly", "like a pirate", "sarcastically"), scripts the line themselves (`start quietly with "hi", then loudly "how are you?"`), or asks for a clearly performative read (poem, dialogue, dramatic scene). """ +
                "When tags are warranted, the set is open-ended — invent whatever bracketed cue fits (emotion, volume, non-verbal reactions, pacing, emphasis, accents, character voices, sound effects). " +
                "Layer freely (`[British accent][exasperated]`), place each tag right before the words it should color, and keep tag names in English even when the spoken text is in another language. " +
                "For accents, prefix with `strong` for thicker (`[strong French accent]`). " +
                "Example: `[whispers] hi [shouts] how are you?`. "

    const val SPEAK_WITH_VOICE =
        "Speaks the given text aloud and sends it as a voice message. " +
                """Use when the user asks to speak, say, voice, or pronounce something out loud ("say it out loud", "send a voice message", "read this aloud"). """ +
                AUDIO_TAG_RULES +
                "Write the spoken words in the language the user spoke, and shorten a text over the limit yourself before calling. " +
                "Text the user must also read goes through `sendMessage`."

    const val TEXT =
        "The exact words to speak, in natural prose, in the user's language. " +
                "Up to $VOICE_TOOLS_MAX_CHARS characters total, including any audio tags. " +
                "No SSML, no markdown. " +
                "A label (`#4`) or `sandbox:<path>` instead speaks the whole text it names."

    const val SEND =
        "`true`, the default, sends it; `false` keeps it under its label for a later call instead."
}
