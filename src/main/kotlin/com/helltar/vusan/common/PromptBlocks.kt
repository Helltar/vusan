package com.helltar.vusan.common

// the block names the prompts use: the operational contract's, those of the initiative look and the diary
// writer, which quote the same chat lines, memory and chat info, and the transcript and days a group log read
// is quoted in. a block added to any of them is added here.
// only these names are neutralized in quoted text: escaping every `<` would mangle someone asking about `<div>`
// or `List<String>`. names generic enough to appear in pasted markup (`user`, `question`, `caption`) are left
// out on purpose. opening tags match with attributes too, so a forged one cannot survive by carrying some.
private val PROMPT_BLOCK_TAG =
    Regex(
        "</?(?:album|attached_file|audio_transcript|chat|chat_info|chat_transcript|check_output|conversation_recap|current_model|" +
                "current_time|day|diary|diary_entries|earlier_entries|earlier_look_back|group_memory|inline_choice|left_alone|" +
                "message_context|operational_contract|personality|quiet_lately|quoted_fragment|recent_chat|" +
                "reply_context|rich_message|scheduled_task|search_results|selected_option|sticker_catalog|text_caption|today|tool_groups|transcript|turn_outcome|" +
                "user_memory|user_message|widget_caption|widget_chat_data|widget_data|widget_public_data|widget_request|your_lines)(?:\\s[^<>\\n]*)?>",
        RegexOption.IGNORE_CASE,
    )

/**
 * Defuses this prompt's own delimiters inside quoted outside text (a message, a transcript, a replied-to
 * post), so no block can be closed early.
 */
internal fun String.neutralizePromptBlocks(): String =
    replace(PROMPT_BLOCK_TAG) { "&lt;${it.value.removePrefix("<")}" }
