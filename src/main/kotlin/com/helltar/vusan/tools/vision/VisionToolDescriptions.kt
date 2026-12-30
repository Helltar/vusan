package com.helltar.vusan.tools.vision

internal object VisionToolDescriptions {

    const val DESCRIBE_IMAGE =
        "Describes an image using vision: the first one attached to the request (a photo or image document, on the current message or the one it replies to), or the one `file` names. " +
                "Use this when the user asks what is visible in the image, asks to explain it, or asks to read visible text/OCR from it. " +
                "To transform or analyze the image programmatically (resize, filters, colors, dimensions) use `runCommand` where it is offered: the same file reaches the turn's directory under `turns/` in the sandbox."

    const val FOCUS =
        "Short focus from the user's request, for example: visible text, UI error, object, person description, meme meaning."

    const val IMAGE_FILE =
        "The image to look at instead of the first attachment: another item of an album (`#0/2`), a file an earlier call made (`#3/1`) or one in the sandbox (`sandbox:frames/012.jpg`)."

    const val DESCRIBE_VIDEO =
        "Watches a video through frames taken out of it: the first one attached to the request (a video, video note, GIF, or video document, on the current message or the one it replies to), or the one `file` names. " +
                "Use this when the user asks what is in the video, what happens in it, what is said in it, or asks to summarize it. " +
                "For a video on YouTube, by link or by name, use `readYouTubeTranscript` from the `youtube` group instead. " +
                "The result also carries what is spoken in the first five minutes, whenever the sound could be transcribed; for later speech, cut that part out in the sandbox and use `transcribeAudio`. " +
                "Frames are sampled rather than continuous, so fast motion between them is not visible. " +
                "A video too large for the chat to serve falls back to its single preview frame, and the result says so. " +
                "For an image call `describeImage` instead."

    const val VIDEO_FOCUS =
        "Short focus from the user's request, for example: what happens, visible text, who is speaking, product shown, meme meaning."

    const val VIDEO_FILE =
        "The video to watch instead of the first attachment: another item of an album (`#0/2`), a file an earlier call made (`#4/1`) or one in the sandbox (`sandbox:cut.mp4`)."
}
