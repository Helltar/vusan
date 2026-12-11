package com.helltar.vusan.agent.presence

import com.helltar.vusan.agent.AgentRequest
import com.helltar.vusan.agent.AgentResult
import com.helltar.vusan.agent.AgentRunner
import com.helltar.vusan.agent.attachedFileContextBlock
import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.agent.ownInitiativeBlock
import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.OutputDelivery
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.ChatContext
import com.helltar.vusan.request.ChatProfileLookup
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.request.SenderContext
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Instant
import kotlin.time.TimeSource

/**
 * What a look set out to do in a turn of the bot's own: [brief] in its own words, the message it is about, if
 * any, with that message's [files], and [leftAlone], the people of the chat who asked not to be written to, as
 * the look was told them.
 */
data class OwnAct(
    val brief: String,
    val anchorMessageId: Int? = null,
    val files: List<AttachedFile> = emptyList(),
    val leftAlone: List<String> = emptyList(),
)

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
    private val groupLog: GroupLogRepository,
    private val leaveAlone: LeaveAloneRepository?,
    private val self: SenderContext,
    private val sandbox: Boolean,
    private val clock: () -> Instant = Instant::now,
) {

    init {
        require(self.isSelf) { "an own turn is the bot's" }
    }

    /** Does [act] in [chat] and posts what came of it, if anything. Returns whether anything reached the chat. */
    suspend fun act(chat: ChatRef, act: OwnAct): Boolean {
        val profile = chatProfiles.of(chat)

        val context =
            RequestContext(
                chat = ChatContext(id = chat.id, isPrivate = false, description = profile.description, capabilities = profile.capabilities),
                sender = self,
                attachedFiles = act.files,
            )

        val task = ownInitiativeBlock(act.brief, act.leftAlone)
        val prompt = (act.files.map { attachedFileContextBlock(it, sandbox) } + task).joinToString("\n\n")

        // every line of an own turn starts the same way, so one grep shows what it set out to do, what it
        // called on the way (the `tool call:` lines between the two) and what came of it
        log.info {
            "own turn start: chat=[$chat] anchor=[${act.anchorMessageId}] files=[${act.files.size}] " +
                "brief=[${act.brief.collapseWhitespaceAndCap(MAX_LOGGED_CHARS)}]"
        }

        val started = TimeSource.Monotonic.markNow()
        val result = runner.handleQueued(AgentRequest(context = context, prompt = prompt, conversationEntry = task))
        val took = started.elapsedNow().inWholeMilliseconds

        // a failed run answers with a canned apology meant for whoever asked, and nobody did
        if (result.failed) {
            log.warn { "own turn end: chat=[$chat] ms=[$took] result=[failed, nothing posted]" }
            return false
        }

        val kept = withoutLeftAlone(chat, result)
        val silent = kept.outputs.isEmpty() && kept.comment.isNullOrBlank()
        val posted = !silent && !delivery.deliverOwnTurn(Destination(chat), kept, act.anchorMessageId).isUnreachable

        log.info {
            "own turn end: chat=[$chat] ms=[$took] posted=[$posted] " +
                "outputs=[${kept.outputs.joinToString { it.output::class.simpleName.orEmpty() }}] " +
                "dropped=[${result.outputs.size - kept.outputs.size}] " +
                "text=[${kept.comment?.collapseWhitespaceAndCap(MAX_LOGGED_CHARS).orEmpty()}]"
        }

        return posted
    }

    // code keeps the promise here as a look does: nothing of an own turn lands on a message of somebody who
    // asked not to be written to. whether a line is meant for them is the model's to keep, and it is told
    private suspend fun withoutLeftAlone(chat: ChatRef, result: AgentResult): AgentResult {
        val leftAlone = leaveAlone?.activeInChat(chat, clock())?.keys.orEmpty()
        if (leftAlone.isEmpty()) return result

        return result.withoutMessagesOf(leftAlone) { groupLog.findMessage(chat, it)?.senderId }
    }

    private companion object {
        val log = KotlinLogging.logger {}

        const val MAX_LOGGED_CHARS = 400
    }
}

/**
 * This result without what lands on a message written by one of [people]: a reaction to it, or anything
 * hung under it as a reply. [authorOf] names who wrote a message of the chat, or `null` when it is not known.
 */
internal suspend fun AgentResult.withoutMessagesOf(people: Set<Long>, authorOf: suspend (messageId: Int) -> Long?): AgentResult =
    copy(
        outputs =
            outputs.filterNot { item ->
                val target = (item.output as? BotOutput.Reaction)?.messageId ?: item.replyTo
                val author = target?.let { authorOf(it) }

                author != null && author in people
            },
    )
