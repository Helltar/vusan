package com.helltar.vusan.agent

import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.tools.ToolGroup

/**
 * One turn to run: where it comes from and what it was asked, from which the runner writes both what the model
 * sees and what history keeps. [replyPrivately] sends the
 * whole answer to the person's private chat from the first output on, as `replyInPrivateMessages` does once
 * the model calls it. [toolGroups] are offered from the first request, for a turn whose input already says
 * which tools answer it.
 */
data class AgentRequest(
    val context: RequestContext,
    val input: TurnInput,
    val replyPrivately: Boolean = false,
    val toolGroups: Set<ToolGroup> = emptySet(),
)
