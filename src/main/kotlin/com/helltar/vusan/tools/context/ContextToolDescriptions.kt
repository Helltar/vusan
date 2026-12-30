package com.helltar.vusan.tools.context

internal object ContextToolDescriptions {

    const val CHECK_CONTEXT_BUDGET =
        "Reports how many tokens this turn has left for tool results; past that they arrive truncated, then empty. " +
                "You are told unasked once the rest runs low, so call it only before a read that may be very large (a full transcript, a wide stretch of the group log, a long file), to choose its range."
}
