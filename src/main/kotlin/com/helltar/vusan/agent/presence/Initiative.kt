package com.helltar.vusan.agent.presence

import com.helltar.vusan.agent.grouplog.AuthorActivity
import com.helltar.vusan.agent.grouplog.GroupLogEntry
import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.agent.grouplog.LoggedFiles
import com.helltar.vusan.agent.grouplog.mediaMarker
import com.helltar.vusan.agent.neutralizePromptBlocks
import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.common.escapeHtml
import com.helltar.vusan.common.limitTo
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.config.InitiativeConfig
import com.helltar.vusan.delivery.ChatPosting
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.OutputDelivery
import com.helltar.vusan.outbox.ALLOWED_REACTION_EMOJI
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.normalizeReactionEmoji
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.ChatRef
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration as JavaDuration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * A chat's stickers, as a look shows them and delivery sends them. The sticker catalog answers both: a
 * look hands back the id it read from the block it was shown, so nothing here holds a sticker's own identity.
 */
interface StickerShortlist {
    suspend fun indexBlockFor(chat: ChatRef): String?
    suspend fun fileIdFor(chat: ChatRef, id: Long): String?
}

/**
 * The bot looking over a group nobody called it into and now and then acting on it: an emoji on a message, a
 * line or a sticker of its own, or, most often, nothing.
 *
 * Code decides whether to look, a model decides what comes of it. A chat is looked at only while people are
 * writing, after a random pause around the configured interval, outside quiet hours, when there is something
 * new and the bot is not already in the conversation. A look sends the group's recent lines to the model
 * unasked, which is why it is limited to chats [isAllowed] still admits.
 *
 * Where a turn of its own can run, a chat people wrote in today that has since gone quiet gets a quiet look
 * too, with only `act` and `silent` open: time of its own while nobody is around. Only while it has had no
 * such turn there today, and only when the newest line is a person's, so whatever it shows from that turn
 * stands unanswered at most once in a row, however dead the chat.
 *
 * It can only add something: a failure, timeout or unreadable answer is silence, and the daily output is
 * bounded whatever the model wants. A person who asked to be left alone is out of reach by code: their lines
 * carry no number, count as nothing new, and the look is told so, since its own line must not be meant for
 * them either.
 *
 * State is process memory; a restart forgets what was looked at and today's count.
 */
class Initiative(
    private val mind: InitiativeMind,
    private val groupLog: GroupLogRepository,
    private val delivery: OutputDelivery,
    private val config: InitiativeConfig,
    private val isAllowed: (ChatRef) -> Boolean,
    private val isAnswering: (ChatRef) -> Boolean = { false },
    private val diary: (suspend (ChatRef) -> String?)? = null,
    private val journal: (suspend (ChatRef) -> String?)? = null,
    private val stickers: StickerShortlist? = null,
    private val leaveAlone: LeaveAloneRepository? = null,
    // the way back to a logged message's file, and whether the model answering right now reads pictures
    private val files: LoggedFiles? = null,
    private val seesPhotos: () -> Boolean = { true },
    // a turn of its own in the chat, tools included, for what a look decides to do rather than say:
    // `OwnTurns.act`, answering whether anything reached the chat
    private val ownTurn: (suspend (chat: ChatRef, act: OwnAct) -> Boolean)? = null,
    private val zone: ZoneId = groupLog.zone,
    private val clock: () -> Instant = Instant::now,
    private val random: Random = Random.Default,
    private val chatPosting: ChatPosting = ChatPosting(),
) {

    private class ChatState(var lastLookAt: Instant, var nextLookAt: Instant) {
        var day: LocalDate? = null
        var said = 0
        var reacted = 0
        var ownTurns = 0
        var lastSaidAt: Instant? = null
        var lastOwnTurnAt: Instant? = null
        var nextQuietLookAt: Instant = nextLookAt

        fun startDay(today: LocalDate) {
            if (day == today) return

            day = today
            said = 0
            reacted = 0
            ownTurns = 0
        }
    }

    private val startedAt = clock()
    private val states = HashMap<ChatRef, ChatState>()

    // a refusal is relevant only until the next membership report for that chat.
    private val unreachable = HashMap<ChatRef, ChatPosting.Change?>()

    fun launchIn(scope: CoroutineScope): Job =
        scope.launch {
            log.info {
                "initiative started: a look about every ${config.intervalMinutes}m per active chat, " +
                        "at most ${config.maxMessagesPerDay} message(s) a day"
            }

            while (true) {
                runCatching { tick() }
                    .onFailure {
                        it.rethrowIfCancellation()
                        log.warn(it) { "initiative pass failed; the next one tries again" }
                    }

                delay(TICK)
            }
        }

    /** One pass over the chats people are writing in right now. */
    suspend fun tick() {
        val now = clock()

        if (now.atZone(zone).hour in config.quietHours) return

        val active = groupLog.activeChats(now - ACTIVE_WITHIN, now).toSet()
        // a chat that went quiet today is a moment of its own, and only a turn of its own is open there
        val alive = if (ownTurn != null) groupLog.activeChats(now - ALIVE_WITHIN, now) else emptyList()

        (active + alive)
            .filter(isAllowed)
            .forEach { chat ->
                val posting = chatPosting[chat]
                if (posting?.canPost == false || (chat in unreachable && unreachable[chat] === posting)) return@forEach

                unreachable.remove(chat)
                runCatching { if (chat in active) glanceAt(chat, now, posting) else quietLookAt(chat, now, posting) }
                    .onFailure {
                        it.rethrowIfCancellation()
                        log.warn(it) { "initiative look failed: chat=[$chat]" }
                    }
            }
    }

    // a new chat waits out a pause too, so a restart never has the bot speak up everywhere at once
    private fun stateOf(chat: ChatRef, now: Instant): ChatState =
        states.getOrPut(chat) { ChatState(lastLookAt = startedAt, nextLookAt = now + nextPause()) }

    private suspend fun glanceAt(chat: ChatRef, now: Instant, posting: ChatPosting.Change?) {
        val state = stateOf(chat, now)

        if (now < state.nextLookAt) return

        state.nextLookAt = now + nextPause()
        state.startDay(LocalDate.ofInstant(now, zone))

        val entries = groupLog.recent(chat, CONTEXT_LINES, since = now - CONTEXT_MAX_AGE)
        val leftAlone = leaveAlone?.activeInChat(chat, now).orEmpty()

        // its own line proves it was here: what stands above has been read, and reacting to it afterward
        // looks like noticing a message it already answered past
        val seenUntil =
            entries.filterNot { it.isFromPerson }.maxOfOrNull { it.sentAt }
                ?.takeIf { it.isAfter(state.lastLookAt) }
                ?: state.lastLookAt

        // lines from someone who asked to be left alone are no reason to look
        val fresh = entries.count { it.isFromPerson && it.sentAt.isAfter(seenUntil) && it.senderId !in leftAlone }

        // the day's count bounds how much it writes, the gap how often; otherwise a lively hour could take
        // the whole day's lines
        val maySpeak =
            state.said < config.maxMessagesPerDay &&
                    state.lastSaidAt?.let { !now.isBefore(it + MIN_GAP_BETWEEN_LINES) } != false
        val mayReact = state.reacted < MAX_REACTIONS_PER_DAY
        // what it makes is a line in the chat, so the day's count and the gap hold for it too
        val mayAct = ownTurn != null && maySpeak

        val skip =
            when {
                fresh < MIN_FRESH_MESSAGES -> "quiet"
                // a turn under way means the bot is answering somebody here: a line now would arrive beside
                // the answer. its own recent line means it was called in or just spoke up, and a second line
                // would talk over itself
                isAnswering(chat) ||
                        entries.any { !it.isFromPerson && it.sentAt.isAfter(now - OWN_LINE_COOLDOWN) } -> "already talking"
                !maySpeak && !mayReact -> BUDGET_SPENT
                else -> null
            }

        if (skip != null) {
            // the last look stays where it was, so what was said meanwhile is still new. a skip cost no model
            // call, so it retries soon instead of waiting a full pause, which would leave a chat that keeps
            // calling the bot hardly any looks
            if (skip != BUDGET_SPENT) state.nextLookAt = now + retryPause()

            log.info { "initiative skip: chat=[$chat] reason=[$skip] fresh=[$fresh]" }
            return
        }

        val glance = Glance(entries, seenUntil, zone, leftAlone.keys)
        state.lastLookAt = now

        val input =
            InitiativeInput(
                now = ZonedDateTime.ofInstant(now, zone),
                lines = glance.lines,
                saidToday = state.said,
                maySpeak = maySpeak,
                mayAct = mayAct,
                ownTurnsToday = state.ownTurns.takeIf { ownTurn != null },
                lastOwnTurnAt = state.lastOwnTurnAt?.let { ZonedDateTime.ofInstant(it, zone) },
                diary = diary?.invoke(chat),
                journal = journal?.invoke(chat),
                leftAlone = leftAloneLines(entries, leftAlone),
                // both serve only a line of its own, so a spent day pays for neither
                quietLately = if (maySpeak) quietLately(chat, now, leftAlone.keys) else emptyList(),
                stickerCatalog = if (maySpeak) stickers?.indexBlockFor(chat) else null,
                photos = photosOf(glance),
            )

        val started = TimeSource.Monotonic.markNow()
        val decision = decide(chat, input)
        if (chatPosting[chat] !== posting) return

        val outcome = act(chat, state, glance, decision, maySpeak, mayReact, mayAct, input.leftAlone)

        log.info {
            "initiative look: chat=[$chat] fresh=[$fresh] photos=[${input.photos.size}] said=[${state.said}/${config.maxMessagesPerDay}] " +
                    "reacted=[${state.reacted}/$MAX_REACTIONS_PER_DAY] $outcome " +
                    "ms=[${started.elapsedNow().inWholeMilliseconds}]" +
                    decision?.why?.let { " why=[$it]" }.orEmpty()
        }
    }

    /**
     * A look at a chat people wrote in today that has gone quiet since: only `act` and `silent` are open. Gates
     * that hold for the rest of the day or until somebody writes are only rechecked now and then, without a log
     * line, since a quiet chat would otherwise log a skip every few minutes all day.
     */
    private suspend fun quietLookAt(chat: ChatRef, now: Instant, posting: ChatPosting.Change?) {
        if (ownTurn == null) return

        val state = stateOf(chat, now)

        if (now < state.nextQuietLookAt) return

        state.nextQuietLookAt = now + QUIET_RECHECK
        state.startDay(LocalDate.ofInstant(now, zone))

        val maySpeak =
            state.said < config.maxMessagesPerDay &&
                    state.lastSaidAt?.let { !now.isBefore(it + MIN_GAP_BETWEEN_LINES) } != false

        if (state.ownTurns > 0 || !maySpeak || isAnswering(chat)) return

        val leftAlone = leaveAlone?.activeInChat(chat, now).orEmpty()
        // its own line standing last means nobody answered what it showed: a dead chat gets nothing more
        // from it until someone writes. a left-alone person writing last is no opening either
        val newest = groupLog.recent(chat, 1, since = now - ALIVE_WITHIN).lastOrNull() ?: return
        if (!newest.isFromPerson || newest.senderId in leftAlone || newest.sentAt.isAfter(now - QUIET_FOR)) return

        val entries = groupLog.recent(chat, CONTEXT_LINES, since = now - CONTEXT_MAX_AGE)
        val seenUntil =
            entries.filterNot { it.isFromPerson }.maxOfOrNull { it.sentAt }
                ?.takeIf { it.isAfter(state.lastLookAt) }
                ?: state.lastLookAt
        val glance = Glance(entries, seenUntil, zone, leftAlone.keys)

        state.lastLookAt = now
        state.nextQuietLookAt = now + QUIET_LOOK_EVERY

        val input =
            InitiativeInput(
                now = ZonedDateTime.ofInstant(now, zone),
                lines = glance.lines,
                saidToday = state.said,
                maySpeak = false,
                mayAct = true,
                ownTurnsToday = state.ownTurns,
                lastOwnTurnAt = state.lastOwnTurnAt?.let { ZonedDateTime.ofInstant(it, zone) },
                quietSince = ZonedDateTime.ofInstant(newest.sentAt, zone),
                diary = diary?.invoke(chat),
                journal = journal?.invoke(chat),
                leftAlone = leftAloneLines(entries, leftAlone),
            )

        val started = TimeSource.Monotonic.markNow()
        val decision = decide(chat, input)
        if (chatPosting[chat] !== posting) return

        val outcome =
            when (decision) {
                null -> "action=[none] result=[no readable decision]"
                is InitiativeDecision.Silent -> "action=[silent]"
                is InitiativeDecision.Act -> ownTurn(chat, state, glance, decision, mayAct = true, input.leftAlone)
                else -> "action=[${decision::class.simpleName?.lowercase()}] result=[not open]"
            }

        log.info {
            "initiative look: chat=[$chat] look=[quiet] quietSince=[${LOGGED_TIME.format(input.quietSince)}] " +
                    "said=[${state.said}/${config.maxMessagesPerDay}] $outcome ms=[${started.elapsedNow().inWholeMilliseconds}]" +
                    decision?.why?.let { " why=[$it]" }.orEmpty()
        }
    }

    // the newest photos among the new lines, for the look to see instead of a label. half of what a chat
    // posts is pictures, and a look that reads only labels has nothing to say about them. nothing is kept of
    // what it saw: nobody asked about the picture, so there is no reading to find later
    private suspend fun photosOf(glance: Glance): List<GlancePhoto> {
        val files = files?.takeIf { seesPhotos() } ?: return emptyList()

        return glance.photos.takeLast(MAX_PHOTOS).mapNotNull { (line, entry) ->
            val file = entry.media?.let { files.fileOf(it, caption = null) {} } ?: return@mapNotNull null
            if ((file.fileSizeBytes ?: 0) > MAX_PHOTO_BYTES) return@mapNotNull null

            runCatching { file.loadBytes() }
                .onFailure {
                    it.rethrowIfCancellation()
                    log.warn { "initiative photo not loaded: chat=[${entry.chat}] msg=[${entry.messageId}] cause=[$it]" }
                }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() && it.size <= MAX_PHOTO_BYTES }
                ?.let { GlancePhoto(line, it, file.mimeType ?: PHOTO_MIME_TYPE) }
        }
    }

    private suspend fun decide(chat: ChatRef, input: InitiativeInput): InitiativeDecision? =
        runCatching { withTimeoutOrNull(MIND_TIMEOUT) { mind.decide(input) } }
            .getOrElse {
                it.rethrowIfCancellation()
                log.warn(it) { "initiative decision failed: chat=[$chat]" }
                null
            }

    // returns the part of the log line saying what came of the look
    private suspend fun act(
        chat: ChatRef,
        state: ChatState,
        glance: Glance,
        decision: InitiativeDecision?,
        maySpeak: Boolean,
        mayReact: Boolean,
        mayAct: Boolean,
        leftAlone: List<String>,
    ): String =
        when (decision) {
            null -> "action=[none] result=[no readable decision]"

            is InitiativeDecision.Silent -> "action=[silent]"

            is InitiativeDecision.React -> {
                val target = glance.messageIdOf(decision.target)
                val emoji = normalizeReactionEmoji(decision.emoji)

                when {
                    !mayReact -> "action=[react] result=[over budget]"
                    target == null -> "action=[react] result=[no such target] target=[${decision.target}]"
                    emoji !in ALLOWED_REACTION_EMOJI -> "action=[react] result=[emoji not allowed] emoji=[$emoji]"

                    else -> {
                        state.reacted++
                        send(chat, BotOutput.Reaction(target, emoji), anchor = null)
                        "action=[react] msg=[$target] emoji=[$emoji]"
                    }
                }
            }

            is InitiativeDecision.Say -> {
                val text = decision.text.limitTo(MAX_SAY_CHARS)
                // an anchor the look never offered is dropped, not refused: the line still stands
                val anchor = decision.replyTo?.let(glance::messageIdOf)

                if (!maySpeak) {
                    "action=[say] result=[over budget]"
                } else {
                    state.said++
                    state.lastSaidAt = clock()
                    // the mind writes plain text; delivery reads telegram html
                    send(chat, BotOutput.Text(text.escapeHtml()), anchor)

                    "action=[${if (anchor == null) "say" else "reply"}]" +
                            anchor?.let { " msg=[$it]" }.orEmpty() +
                            " chars=[${text.length}] text=[${text.collapseWhitespaceAndCap(MAX_LOGGED_TEXT_CHARS)}]"
                }
            }

            is InitiativeDecision.Sticker -> sticker(chat, state, glance, decision, maySpeak)

            is InitiativeDecision.Act -> ownTurn(chat, state, glance, decision, mayAct, leftAlone)
        }

    // counted before it runs: a turn that came to nothing still took its place in the day, or a brief that
    // keeps failing would be tried at every look
    private suspend fun ownTurn(
        chat: ChatRef,
        state: ChatState,
        glance: Glance,
        decision: InitiativeDecision.Act,
        mayAct: Boolean,
        leftAlone: List<String>,
    ): String {
        val run = ownTurn?.takeIf { mayAct } ?: return "action=[act] result=[over budget]"
        val brief = decision.brief.limitTo(MAX_BRIEF_CHARS)
        val anchor = decision.target?.let(glance::messageIdOf)

        state.said++
        state.lastSaidAt = clock()
        state.ownTurns++
        state.lastOwnTurnAt = state.lastSaidAt

        val posted = run(chat, OwnAct(brief, anchor, listOfNotNull(decision.target?.let { photoFileOf(glance, it) }), leftAlone))

        return "action=[act]" + anchor?.let { " msg=[$it]" }.orEmpty() + " posted=[$posted]" +
            " brief=[${brief.collapseWhitespaceAndCap(MAX_LOGGED_TEXT_CHARS)}]"
    }

    // the photo of a numbered line, as a file the turn takes with it the way a message brings its own
    private fun photoFileOf(glance: Glance, line: Int): AttachedFile? =
        glance.photos.firstOrNull { it.first == line }?.second?.media?.let { files?.fileOf(it, caption = null) {} }

    // a sticker is a message, so it counts as a line: gap and count included
    private suspend fun sticker(
        chat: ChatRef,
        state: ChatState,
        glance: Glance,
        decision: InitiativeDecision.Sticker,
        maySpeak: Boolean,
    ): String {
        if (!maySpeak) return "action=[sticker] result=[over budget]"

        // an id the shortlist never listed, or no shortlist at all, sends nothing
        val fileId =
            stickers?.fileIdFor(chat, decision.id)
                ?: return "action=[sticker] result=[no such sticker] id=[${decision.id}]"
        val anchor = decision.replyTo?.let(glance::messageIdOf)

        state.said++
        state.lastSaidAt = clock()
        send(chat, BotOutput.Sticker(fileId, catalogId = decision.id), anchor)

        return "action=[sticker] id=[${decision.id}]" + anchor?.let { " msg=[$it]" }.orEmpty()
    }

    private suspend fun send(chat: ChatRef, output: BotOutput, anchor: Int?) {
        val posting = chatPosting[chat]
        if (posting?.canPost == false) return

        if (delivery.deliverUnprompted(Destination(chat), listOf(output), anchor).isUnreachable) {
            unreachable[chat] = posting
            log.warn { "initiative stopped for a chat that no longer accepts the bot: chat=[$chat]" }
        }
    }

    // people who wrote a noticeable share here and have been gone longer than a weekend. asking after
    // somebody is addressing them, so a person who asked to be left alone is not missed out loud
    private suspend fun quietLately(chat: ChatRef, now: Instant, leftAlone: Set<Long>): List<String> =
        groupLog.authorActivity(chat, since = now - ABSENCE_LOOKBACK)
            .filter { it.messages >= ABSENCE_MIN_MESSAGES && it.lastSeenAt.isBefore(now - ABSENCE_AFTER) }
            .filterNot { it.senderId in leftAlone }
            .sortedByDescending(AuthorActivity::messages)
            .take(MAX_QUIET_PEOPLE)
            .map { "${it.name} — last wrote ${JavaDuration.between(it.lastSeenAt, now).toDays()} days ago" }

    // the left-alone people in the window, under the names the glance uses; someone with no line in it is
    // omitted
    private fun leftAloneLines(entries: List<GroupLogEntry>, leftAlone: Map<Long, Instant>): List<String> =
        entries
            .filter { it.isFromPerson && it.senderId in leftAlone }
            .distinctBy { it.senderId }
            .map { entry ->
                val until = leftAlone.getValue(checkNotNull(entry.senderId))
                "${entry.glanceAuthor()} — asked you not to write to them, until ${LEFT_ALONE_END.format(ZonedDateTime.ofInstant(until, zone))}"
            }

    private fun nextPause(): Duration = config.intervalMinutes.minutes * (PAUSE_MIN_SHARE + random.nextDouble())

    private fun retryPause(): Duration = RETRY_AFTER_SKIP * (1 + random.nextDouble())

    private companion object {
        val TICK = 1.minutes

        // a chat is worth a look only while people are in it; otherwise the bot talks to itself
        val ACTIVE_WITHIN = 15.minutes
        const val MIN_FRESH_MESSAGES = 3
        val OWN_LINE_COOLDOWN = 5.minutes

        // a quiet look comes to a chat people wrote in within the last day and nobody for the last two hours,
        // at most every three hours; a gate that turned one away is checked again ten minutes later
        val ALIVE_WITHIN = 24.hours
        val QUIET_FOR = 2.hours
        val QUIET_LOOK_EVERY = 3.hours
        val QUIET_RECHECK = 10.minutes

        // a skipped look retries after this to twice this
        val RETRY_AFTER_SKIP = 5.minutes

        // between two lines of its own in one chat, whatever is left of the day's count; reactions are not
        // held back
        val MIN_GAP_BETWEEN_LINES = 90.minutes

        const val BUDGET_SPENT = "budget spent"

        // a pause runs from half the interval to one and a half of it
        const val PAUSE_MIN_SHARE = 0.5

        // a lively half hour runs past thirty lines, and someone back after a slow afternoon reads further
        // than ninety minutes
        const val CONTEXT_LINES = 60
        val CONTEXT_MAX_AGE = 6.hours

        // the chat model answers this, reasoning included, and nothing waits on it
        val MIND_TIMEOUT = 90.seconds

        const val MAX_REACTIONS_PER_DAY = 15

        // a look carries a few pictures, not an album: each is a few hundred tokens of every look's request
        const val MAX_PHOTOS = 3
        const val MAX_PHOTO_BYTES = 4L * 1024 * 1024
        const val PHOTO_MIME_TYPE = "image/jpeg"
        const val MAX_SAY_CHARS = 500

        const val MAX_BRIEF_CHARS = 500
        const val MAX_LOGGED_TEXT_CHARS = 200

        val ABSENCE_LOOKBACK = 30.days
        val ABSENCE_AFTER = 3.days
        const val ABSENCE_MIN_MESSAGES = 20L
        const val MAX_QUIET_PEOPLE = 5

        val LEFT_ALONE_END: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        val LOGGED_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        val log = KotlinLogging.logger {}
    }
}

/**
 * The recent chat as one look shows it, and the way back from a number the model points at to its message.
 * Message ids are never shown: only lines a person wrote after [seenUntil] (the last look, or the bot's own
 * later line) get a number, so a decision cannot reach past what the look showed. A line by somebody in
 * [leftAlone] never gets one, so no reaction or reply can reach them.
 */
private class Glance(entries: List<GroupLogEntry>, seenUntil: Instant, zone: ZoneId, leftAlone: Set<Long>) {

    private val targets = HashMap<Int, Int>()
    private val photoLines = ArrayList<Pair<Int, GroupLogEntry>>()

    val lines: List<ChatGlanceLine> =
        entries.mapNotNull { entry ->
            val content = entry.glanceContent() ?: return@mapNotNull null
            val fresh = entry.sentAt.isAfter(seenUntil)

            val number =
                entry.messageId
                    ?.takeIf { fresh && entry.isFromPerson && entry.senderId !in leftAlone }
                    ?.let { id -> (targets.size + 1).also { targets[it] = id } }

            if (number != null && entry.kind == PHOTO_KIND && entry.media != null) photoLines += number to entry

            ChatGlanceLine(
                number = number,
                time = TIME.format(ZonedDateTime.ofInstant(entry.sentAt, zone)),
                author = entry.glanceAuthor(),
                content = content,
                fresh = fresh,
            )
        }

    /** The numbered lines that are photos the log can open, oldest first, each with its number. */
    val photos: List<Pair<Int, GroupLogEntry>>
        get() = photoLines

    fun messageIdOf(number: Int): Int? = targets[number]

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}

private const val MAX_LINE_CHARS = 300

// the kind the log gives a photo message; a picture sent as a document or a sticker is another kind
private const val PHOTO_KIND = "photo"
private const val OWN_AUTHOR = "you"
private const val UNKNOWN_AUTHOR = "someone"

private val GroupLogEntry.isFromPerson: Boolean
    get() = kind != GroupLogEntry.BOT_KIND

// names, channel titles and words are user text going into a prompt: defused like a turn's transcript, so
// nobody opens a block in it
private fun GroupLogEntry.glanceAuthor(): String =
    (if (isFromPerson) senderUsername ?: senderName ?: UNKNOWN_AUTHOR else OWN_AUTHOR).neutralizePromptBlocks()

// labeled as a turn's transcript labels it: a photo without a caption has neither a descriptor nor a text,
// and without its `[photo]` it would count as new while showing no line to react to
private fun GroupLogEntry.glanceContent(): String? {
    val forward = forwardFrom?.let { "[forward from $it]" }

    return listOfNotNull(forward, mediaMarker(), text?.limitTo(MAX_LINE_CHARS))
        .joinToString(" ")
        .neutralizePromptBlocks()
        .takeIf { it.isNotBlank() }
}

private operator fun Instant.minus(duration: Duration): Instant = minus(duration.toJavaDuration())

private operator fun Instant.plus(duration: Duration): Instant = plus(duration.toJavaDuration())
