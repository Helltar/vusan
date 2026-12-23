package com.helltar.vusan.presence

import com.helltar.vusan.common.repeatEvery
import com.helltar.vusan.grouplog.AuthorActivity
import com.helltar.vusan.grouplog.GroupLogEntry
import com.helltar.vusan.grouplog.GroupLogRepository
import com.helltar.vusan.grouplog.LoggedFiles
import com.helltar.vusan.grouplog.mediaMarker
import com.helltar.vusan.common.neutralizePromptBlocks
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
import com.helltar.vusan.request.ChatProfileLookup
import com.helltar.vusan.request.ChatCapabilities
import com.helltar.vusan.request.ChatRef
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
 * A chat's stickers, as a look is shown and searches them and delivery sends them. The sticker catalog answers all
 * three: a look or a pick hands back the id of a sticker it was shown, so nothing here holds a sticker's own identity.
 */
interface StickerShortlist {
    suspend fun hasStickers(chat: ChatRef): Boolean

    /** The `<sticker_catalog>` block of ready stickers, as a turn is shown it. */
    suspend fun indexBlockFor(chat: ChatRef): String?

    /** Up to [limit] of the chat's stickers for [want]: what a search finds first, then a varied draw. */
    suspend fun candidatesFor(chat: ChatRef, want: String, limit: Int): List<StickerCandidate>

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
    // the chat's title and description, and the entries of its group memory
    private val chatProfile: ChatProfileLookup? = null,
    private val groupMemory: (suspend (ChatRef) -> List<String>)? = null,
    private val stickers: StickerShortlist? = null,
    private val leaveAlone: LeaveAloneRepository? = null,
    // the way back to a logged message's file, and whether the model answering right now reads pictures
    private val files: LoggedFiles? = null,
    private val seesPhotos: () -> Boolean = { true },
    private val zone: ZoneId = groupLog.zone,
    private val clock: () -> Instant = Instant::now,
    private val random: Random = Random.Default,
    private val chatPosting: ChatPosting,
) {

    private class ChatState(var lastLookAt: Instant, var nextLookAt: Instant) {
        var day: LocalDate? = null
        var said = 0
        var reacted = 0
        var stickers = 0
        var lastSaidAt: Instant? = null
        var lastStickerAt: Instant? = null

        fun startDay(today: LocalDate) {
            if (day == today) return

            day = today
            said = 0
            reacted = 0
            stickers = 0
        }
    }

    // what this look may still do, by the day's allowances
    private class Allowed(val say: Boolean, val react: Boolean, val sticker: Boolean)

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

            repeatEvery(TICK, { log.warn(it) { "initiative pass failed; the next one tries again" } }) { tick() }
        }

    /** One pass over the chats people are writing in right now. */
    suspend fun tick() {
        val now = clock()

        if (now.atZone(zone).hour in config.quietHours) return

        groupLog.activeChats(now - ACTIVE_WITHIN, now)
            .filter(isAllowed)
            .forEach { chat ->
                val posting = chatPosting[chat]
                if (posting?.canPost == false || (chat in unreachable && unreachable[chat] === posting)) return@forEach

                unreachable.remove(chat)
                // by the clock of this chat's turn: a look at the one before may have taken a minute
                runCatching { glanceAt(chat, clock(), posting) }
                    .onFailure {
                        it.rethrowIfCancellation()
                        log.warn(it) { "initiative look failed: chat=[$chat]" }
                    }
            }
    }

    private suspend fun glanceAt(chat: ChatRef, now: Instant, posting: ChatPosting.Change?) {
        // a new chat waits out a pause too, so a restart never has the bot speak up everywhere at once
        val state = states.getOrPut(chat) { ChatState(lastLookAt = startedAt, nextLookAt = now + nextPause()) }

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
        val profile = chatProfile?.of(chat)
        val accepts = profile?.capabilities ?: ChatCapabilities.UNRESTRICTED

        val maySpeak =
            state.said < config.maxMessagesPerDay &&
                    state.lastSaidAt?.let { !now.isBefore(it + MIN_GAP_BETWEEN_LINES) } != false
        val mayReact = accepts.reactions && state.reacted < MAX_REACTIONS_PER_DAY

        // a sticker answers a moment the way a reaction does, so it does not spend the day's lines; its own count
        // and gap keep it from becoming the bot's whole voice
        val maySticker =
            accepts.stickersAndAnimations &&
                    state.stickers < MAX_STICKERS_PER_DAY &&
                    state.lastStickerAt?.let { !now.isBefore(it + MIN_GAP_BETWEEN_STICKERS) } != false &&
                    stickers?.hasStickers(chat) == true

        val skip =
            when {
                fresh < MIN_FRESH_MESSAGES -> "quiet"
                // a turn under way means the bot is answering somebody here: a line now would arrive beside
                // the answer. its own recent line means it was called in or just spoke up, and a second line
                // would talk over itself
                isAnswering(chat) ||
                        entries.any { !it.isFromPerson && it.sentAt.isAfter(now - OWN_LINE_COOLDOWN) } -> "already talking"
                !maySpeak && !mayReact && !maySticker -> BUDGET_SPENT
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
                chatTitle = profile?.title,
                chatDescription = profile?.description,
                groupMemory = groupMemory?.invoke(chat).orEmpty(),
                diary = diary?.invoke(chat),
                ownLines = if (maySpeak) ownLines(chat, now, entries) else emptyList(),
                leftAlone = leftAloneLines(entries, leftAlone),
                // serves only a line of its own, so a spent day pays for none
                quietLately = if (maySpeak) quietLately(chat, now, leftAlone.keys) else emptyList(),
                maySticker = maySticker,
                stickerCatalog = if (maySticker) stickers?.indexBlockFor(chat) else null,
                photos = photosOf(glance),
            )

        val started = TimeSource.Monotonic.markNow()
        val decision = decide(chat, input)
        if (chatPosting[chat] !== posting) return

        // the look took a while, and somebody may have called the bot meanwhile: its own line would land beside the
        // answer
        if (isAnswering(chat)) return log.info { "initiative look dropped: chat=[$chat] reason=[already talking]" }

        val outcome = act(chat, state, glance, decision, Allowed(maySpeak, mayReact, maySticker))

        log.info {
            "initiative look: chat=[$chat] fresh=[$fresh] photos=[${input.photos.size}] said=[${state.said}/${config.maxMessagesPerDay}] " +
                    "reacted=[${state.reacted}/$MAX_REACTIONS_PER_DAY] stickers=[${state.stickers}/$MAX_STICKERS_PER_DAY] $outcome " +
                    "ms=[${started.elapsedNow().inWholeMilliseconds}]" +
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
        allowed: Allowed,
    ): String =
        when (decision) {
            null -> "action=[none] result=[no readable decision]"

            is InitiativeDecision.Silent -> "action=[silent]"

            is InitiativeDecision.React -> {
                val target = glance.messageIdOf(decision.target)
                val emoji = normalizeReactionEmoji(decision.emoji)

                when {
                    !allowed.react -> "action=[react] result=[over budget]"
                    target == null -> "action=[react] result=[no such target] target=[${decision.target}]"
                    emoji !in ALLOWED_REACTION_EMOJI -> "action=[react] result=[emoji not allowed] emoji=[$emoji]"

                    else -> {
                        state.reacted++
                        send(Destination(chat), BotOutput.Reaction(target, emoji), anchor = null)
                        "action=[react] msg=[$target] emoji=[$emoji]"
                    }
                }
            }

            is InitiativeDecision.Say -> {
                val text = decision.text.limitTo(MAX_SAY_CHARS)
                // an anchor the look never offered is dropped, not refused: the line still stands
                val anchor = decision.replyTo?.let(glance::messageIdOf)

                if (!allowed.say) {
                    "action=[say] result=[over budget]"
                } else {
                    state.said++
                    state.lastSaidAt = clock()
                    // the mind writes plain text; delivery reads telegram html
                    send(Destination(chat, glance.topicOf(decision.replyTo)), BotOutput.Text(text.escapeHtml()), anchor)

                    "action=[${if (anchor == null) "say" else "reply"}]" +
                            anchor?.let { " msg=[$it]" }.orEmpty() +
                            " chars=[${text.length}] text=[${text.collapseWhitespaceAndCap(MAX_LOGGED_TEXT_CHARS)}]"
                }
            }

            is InitiativeDecision.Sticker -> sticker(chat, state, glance, decision, allowed.sticker)
        }

    // a look picks from the few it was shown, or says what it is after when none of them fits: then the chat's whole
    // collection is searched for it and a second call picks among what came back, so the choice is not held to a
    // handful drawn before anyone knew what was wanted
    private suspend fun sticker(
        chat: ChatRef,
        state: ChatState,
        glance: Glance,
        decision: InitiativeDecision.Sticker,
        maySticker: Boolean,
    ): String {
        val asked = decision.id?.let { "id=[$it]" } ?: "want=[${decision.want}]"
        val shortlist = stickers?.takeIf { maySticker } ?: return "action=[sticker] result=[over budget] $asked"

        val (picked, found) = decision.id?.let { it to "" } ?: searchedSticker(chat, shortlist, glance, decision)

        // an unreadable pick, an id nobody offered or a sticker gone since sends nothing and spends nothing
        val fileId =
            picked?.let { shortlist.fileIdFor(chat, it) }
                ?: return "action=[sticker] result=[nothing fit] $asked$found"
        val anchor = decision.replyTo?.let(glance::messageIdOf)

        state.stickers++
        state.lastStickerAt = clock()
        send(Destination(chat, glance.topicOf(decision.replyTo)), BotOutput.Sticker(fileId, catalogId = picked), anchor)

        return "action=[sticker] id=[$picked]" + decision.want?.let { " want=[$it]" }.orEmpty() + found +
                anchor?.let { " msg=[$it]" }.orEmpty()
    }

    // the id picked for the look's want, if any, and how many candidates the pick was shown, for the log
    private suspend fun searchedSticker(
        chat: ChatRef,
        shortlist: StickerShortlist,
        glance: Glance,
        decision: InitiativeDecision.Sticker,
    ): Pair<Long?, String> {
        val want = requireNotNull(decision.want)
        val candidates = shortlist.candidatesFor(chat, want, MAX_STICKER_CANDIDATES)
        val answering = decision.replyTo?.let(glance::lineOf)

        val picked =
            candidates.takeIf { it.isNotEmpty() }
                ?.let { pickSticker(chat, StickerPick(want, answering, it)) }
                ?.takeIf { id -> candidates.any { it.id == id } }

        return picked to " candidates=[${candidates.size}]"
    }

    private suspend fun pickSticker(chat: ChatRef, pick: StickerPick): Long? =
        runCatching { withTimeoutOrNull(MIND_TIMEOUT) { mind.pickSticker(pick) } }
            .getOrElse {
                it.rethrowIfCancellation()
                log.warn(it) { "sticker pick failed: chat=[$chat]" }
                null
            }

    private suspend fun send(target: Destination, output: BotOutput, anchor: Int?) {
        val chat = target.chat
        val posting = chatPosting[chat]
        if (posting?.canPost == false) return

        if (delivery.deliverUnprompted(target, listOf(output), anchor).isUnreachable) {
            unreachable[chat] = posting
            log.warn { "initiative stopped for a chat that no longer accepts the bot: chat=[$chat]" }
        }
    }

    // the look's own window forgets a line within hours, and without this the same question or joke comes back the
    // next day. lines the window still shows are left out
    private suspend fun ownLines(chat: ChatRef, now: Instant, shown: List<GroupLogEntry>): List<String> {
        val shownIds = shown.mapTo(HashSet()) { it.logId }

        return groupLog.unpromptedLines(chat, since = now - OWN_LINES_MAX_AGE, limit = MAX_OWN_LINES)
            .filterNot { it.logId in shownIds }
            .mapNotNull { entry ->
                entry.glanceContent()?.let { "${OWN_LINE_TIME.format(ZonedDateTime.ofInstant(entry.sentAt, zone))}: $it" }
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
            .map { "${it.name.neutralizePromptBlocks()} — last wrote ${JavaDuration.between(it.lastSeenAt, now).toDays()} days ago" }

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

        // a skipped look retries after this to twice this
        val RETRY_AFTER_SKIP = 5.minutes

        // between two lines of its own in one chat, whatever is left of the day's count; reactions and stickers
        // are not held back by it
        val MIN_GAP_BETWEEN_LINES = 90.minutes

        // stickers keep their own count and gap, apart from the lines
        const val MAX_STICKERS_PER_DAY = 3
        val MIN_GAP_BETWEEN_STICKERS = 45.minutes

        // what a pick reads: room for every close search match and a varied rest, at a few thousand tokens
        const val MAX_STICKER_CANDIDATES = 80

        const val BUDGET_SPENT = "budget spent"

        // a pause runs from half the interval to one and a half of it
        const val PAUSE_MIN_SHARE = 0.5

        // a lively half hour runs past thirty lines, and someone back after a slow afternoon reads further
        // than ninety minutes
        const val CONTEXT_LINES = 60
        val CONTEXT_MAX_AGE = 6.hours

        // a few times the day's lines, so the count never cuts the days short
        val OWN_LINES_MAX_AGE = 3.days
        const val MAX_OWN_LINES = 20
        val OWN_LINE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        // the chat model answers this, reasoning included, and nothing waits on it
        val MIND_TIMEOUT = 90.seconds

        const val MAX_REACTIONS_PER_DAY = 8

        // a look carries a few pictures, not an album: each is a few hundred tokens of every look's request
        const val MAX_PHOTOS = 3
        const val MAX_PHOTO_BYTES = 4L * 1024 * 1024
        const val PHOTO_MIME_TYPE = "image/jpeg"
        const val MAX_SAY_CHARS = 500
        const val MAX_LOGGED_TEXT_CHARS = 200

        val ABSENCE_LOOKBACK = 30.days
        val ABSENCE_AFTER = 3.days
        const val ABSENCE_MIN_MESSAGES = 20L
        const val MAX_QUIET_PEOPLE = 5

        val LEFT_ALONE_END: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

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
    private val topics = HashMap<Int, Int?>()
    private val photoLines = ArrayList<Pair<Int, GroupLogEntry>>()

    val lines: List<ChatGlanceLine> =
        entries.mapNotNull { entry ->
            val content = entry.glanceContent() ?: return@mapNotNull null
            val fresh = entry.sentAt.isAfter(seenUntil)

            val number =
                entry.messageId
                    ?.takeIf { fresh && entry.isFromPerson && entry.senderId !in leftAlone }
                    ?.let { id -> (targets.size + 1).also { targets[it] = id } }

            if (number != null) topics[number] = entry.threadId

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

    /**
     * The forum topic of line [number], or for a line that answers none the topic people wrote in last: what the
     * look has to say came from there, and unaddressed it would land in General.
     */
    fun topicOf(number: Int?): Int? = topics[number?.takeIf { it in topics } ?: targets.size]

    /** The numbered line as the look showed it, author and all. */
    fun lineOf(number: Int): String? = lines.firstOrNull { it.number == number }?.let { "${it.author}: ${it.content}" }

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
