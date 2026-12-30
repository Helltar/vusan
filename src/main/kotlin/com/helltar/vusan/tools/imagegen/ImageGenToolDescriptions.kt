package com.helltar.vusan.tools.imagegen

import com.helltar.vusan.tools.imagegen.ImageGenTools.Companion.IMAGE_PROMPT_MAX_CHARS

internal object ImageGenToolDescriptions {

    const val GENERATE_IMAGE =
        "Generate a brand-new image from a text description and send it to the chat as a photo. " +
                """Use when the user asks to draw, paint, generate, imagine, or make a picture/image of something ("draw a cat in space", "generate a logo", "make me a wallpaper"). """ +
                "For a real photo of a real thing use `searchImages` where it is offered, or `pageImages` on a page that shows it, and for charts or plots from data use `runCommand`. " +
                "Write a vivid, detailed `prompt`; the model follows detailed prompts far better than terse ones. " +
                "Set `selfPortrait` to `true` when the picture is of you, so it shows your own face instead of an invented one. " +
                "Words that belong with the picture are your plain closing text, which becomes its caption; do not announce that it was made."

    const val PROMPT =
        "Detailed description of the image to generate, written in English for best results (translate the user's request if needed). " +
                "Describe the subject, style, composition, lighting, and mood. " +
                "Up to $IMAGE_PROMPT_MAX_CHARS characters."

    const val ORIENTATION =
        "Aspect ratio of the image. " +
                "Use `square` (default, 1:1), `portrait` (2:3) for posters or full-body characters, `landscape` (3:2) for scenery and group scenes, `story` (9:16) for phone wallpapers and stories, or `banner` (16:9) for desktop wallpapers and covers."

    const val SELF_PORTRAIT =
        "Whether the picture shows you. " +
                """Set it to `true` for a selfie, a photo or drawing of yourself, you in some place, outfit, era, or art style, or you next to someone else ("send a selfie", "draw yourself as an anime character"). """ +
                "Your own reference photo is then used as the subject, so you look like the same person in every picture you send. " +
                "With `true`, write the `prompt` about the scene, pose, clothing, and mood only — your face, hair, and build come from that photo, not from the text. " +
                "Say how the shot is framed and what you are doing in it — where you are looking, close-up or full height, mid-turn, over the shoulder, caught laughing — because whatever you leave out is copied from that photo, and every picture ends up the same head at the same angle. " +
                "Leave it `false` (the default) for every picture that is not of you."

    const val SEND =
        "`true`, the default, sends it; `false` keeps it under its label for a later call instead."

    const val SPOILER =
        "`true` blurs it until tapped, for a reveal, a punchline or what the user asked to hide."

    const val EDIT_IMAGE =
        "Edit the image or images attached to this turn (a photo the user sent, an album of them, or a replied-to image), or the ones `images` names, and send the result as one photo. " +
                """Use when the user asks to change, modify, fix, retouch, add to, remove from, restyle, or recolor an image they provided ("remove the background", "add a hat to the cat", "make it look like winter", "turn this into a watercolor"). """ +
                """When several images are attached it edits them into a single picture, so it is also the tool for "merge these", "put us in one photo", "add this logo to that poster", or a collage. """ +
                "This requires an image: if none is attached or was made this turn, ask the user to send or reply to one instead of calling this tool. " +
                "To create a brand-new picture from scratch use `generateImage`; to answer questions about what is visible use `describeImage`; for data-driven charts use `runCommand`. " +
                "Words that belong with the picture are your plain closing text, which becomes its caption; do not announce that it was made."

    const val EDIT_PROMPT =
        "Description of the change to apply to the attached image, written in English for best results (translate the user's request if needed). " +
                "State what should change and how, and keep the rest of the image intact unless the user asks otherwise. " +
                "Up to $IMAGE_PROMPT_MAX_CHARS characters."

    const val EDIT_ORIENTATION =
        "Aspect ratio of the edited image. " +
                "Use `auto` (default) to keep the dimensions close to the original; " +
                "use `square` (1:1), `portrait` (2:3), `landscape` (3:2), `story` (9:16), or `banner` (16:9) " +
                "only when the user explicitly wants to change the framing."

    const val EDIT_WITH_YOURSELF =
        "Whether you are in the edited picture. " +
                """Set it to `true` when the user wants you together with what they sent ("photoshop yourself into this", "a selfie of you and my cat", "put yourself in this room"). """ +
                "Your own reference photo is then added as the first source image, so you look like the same person as in every other picture you send, " +
                "and the attached images are the scene you are placed into. " +
                "Write the `prompt` about where you are in that scene and what you are doing there. " +
                "Leave it `false` (the default) for an ordinary edit of the user's own images."

    const val EDIT_IMAGES =
        "The images to edit instead of the attachments, in order: items of an album (`#0/2`), files earlier calls made (`#3/1`) or files in the sandbox (`sandbox:out/poster.png`)."

    const val EDIT_SEND =
        "`true`, the default, sends it; `false` keeps it under its label for a later call instead."

    const val EDIT_SPOILER =
        "`true` blurs it until tapped, for a reveal, a punchline or what the user asked to hide."
}
