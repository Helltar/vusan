package com.helltar.vusan.agent.presence

import com.helltar.vusan.agent.AgentRequest
import com.helltar.vusan.agent.AgentRunner
import com.helltar.vusan.agent.attachedFileContextBlock
import com.helltar.vusan.agent.ownInitiativeBlock
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.OutputDelivery
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.ChatContext
import com.helltar.vusan.request.ChatProfileLookup
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.request.SenderContext
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * A turn the bot runs as itself in one chat, with nobody having asked: the whole agent, tools included, on a
 * brief of its own. The turn belongs to a conversation of the bot's own in that chat, so what it did there is
 * its history there and nobody else's, and its home on the sandbox server is that chat's alone: the bot is in
 * every chat, and nothing it took from one may lie beside it in the next.
 */
class OwnTurns(
    private val runner: AgentRunner,
    private val delivery: OutputDelivery,
    private val chatProfiles: ChatProfileLookup,
    private val self: SenderContext,
    private val sandbox: Boolean,
) {

    init {
        require(self.isSelf) { "an own turn is the bot's" }
    }

    /**
     * Does [brief] in [chat] and posts what came of it, under [anchorMessageId] while that message stands.
     * [files] are what the brief is about, attached as a message's own files would be. Returns whether
     * anything reached the chat.
     */
    suspend fun act(chat: ChatRef, brief: String, anchorMessageId: Int?, files: List<AttachedFile>): Boolean {
        val profile = chatProfiles.of(chat)

        val context =
            RequestContext(
                chat = ChatContext(id = chat.id, isPrivate = false, description = profile.description, capabilities = profile.capabilities),
                sender = self,
                attachedFiles = files,
            )

        val task = ownInitiativeBlock(brief)
        val prompt = (files.map { attachedFileContextBlock(it, sandbox) } + task).joinToString("\n\n")

        val result = runner.handleQueued(AgentRequest(context = context, prompt = prompt, conversationEntry = task))

        // a failed run answers with a canned apology meant for whoever asked, and nobody did
        if (result.failed) {
            log.warn { "own turn failed, nothing posted: chat=[$chat]" }
            return false
        }

        if (result.outputs.isEmpty() && result.comment.isNullOrBlank()) return false

        return !delivery.deliverOwnTurn(Destination(chat), result, anchorMessageId).isUnreachable
    }

    private companion object {
        val log = KotlinLogging.logger {}
    }
}
