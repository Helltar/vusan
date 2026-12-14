package com.helltar.vusan.tools

/**
 * What the agent is busy with while a tool runs, so the chat can show it as a chat action and in the live
 * status: a tool names its own with [Activity]. The telegram layer owns both renderings.
 */
enum class ToolActivity {
    WRITING,
    SEARCHING_WEB,
    READING_PAGE,
    READING_CHANNEL,
    READING_TRANSCRIPT,
    READING_CHAT_LOG,
    SEARCHING_IMAGES,
    SEARCHING_GIF,
    DRAWING,
    FILMING,
    RUNNING_CODE,
    LOOKING_AT_IMAGE,
    WATCHING_VIDEO,
    DOWNLOADING_VIDEO,
    DOWNLOADING_AUDIO,
    SENDING_FILE,
    SPEAKING,
    REMEMBERING,
    MANAGING_TASKS,
}
