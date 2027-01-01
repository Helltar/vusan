package com.helltar.vusan.scheduler

import com.helltar.vusan.common.FileMemory
import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.common.isEffectivelyBlank
import com.helltar.vusan.common.repeatEvery
import com.helltar.vusan.agent.AgentRequest
import com.helltar.vusan.agent.AgentRunner
import com.helltar.vusan.presence.LeaveAloneRepository
import com.helltar.vusan.agent.TurnInput
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.common.runInOwnJob
import com.helltar.vusan.delivery.ChatPosting
import com.helltar.vusan.delivery.DeliveryOutcome
import com.helltar.vusan.delivery.OutputDelivery
import com.helltar.vusan.delivery.TurnDelivery
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.request.AccessPolicy
import com.helltar.vusan.request.ChatCapabilities
import com.helltar.vusan.request.ChatMembership
import com.helltar.vusan.request.ChatProfile
import com.helltar.vusan.request.ChatProfileLookup
import com.helltar.vusan.request.ChatRef
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import com.helltar.vusan.request.ConversationScope
import com.helltar.vusan.request.personKey
import com.helltar.vusan.tasks.Recurrence
import com.helltar.vusan.tasks.ScheduledTask
import com.helltar.vusan.tasks.TasksRepository
import com.helltar.vusan.tasks.attribution
import com.helltar.vusan.tasks.destination
import com.helltar.vusan.tasks.formatFire
import com.helltar.vusan.tasks.toRequestContext
import com.helltar.vusan.tools.sandbox.CommandStatus
import com.helltar.vusan.tools.sandbox.SandboxClient
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fires due tasks as agent turns. Conversations fire side by side, at most [MAX_PARALLEL_FIRES] at once, so one
 * person's long task never makes another's late; one conversation's tasks go in order, as its turns do.
 */
class TaskScheduler(
    private val repo: TasksRepository,
    private val agentRunner: AgentRunner,
    private val delivery: OutputDelivery,
    private val chatProfiles: ChatProfileLookup,
    // no default: an empty policy allows nobody, and a scheduler silently firing nothing is worse than one
    // that refuses to build.
    private val accessPolicy: AccessPolicy,
    // whether a task's owner is still in its group, and the bot; no default either, or a missing check would go
    // unnoticed
    private val membership: ChatMembership,
    // who asked not to be written to: a follow-up of the bot's own would break that
    private val leaveAlone: LeaveAloneRepository? = null,
    private val chatPosting: ChatPosting,
    // shared with the turns people start: every turn's files are in one heap
    private val fileMemory: FileMemory,
    // where a task's check runs; without one, a task that has a check is skipped
    private val sandboxClient: SandboxClient? = null,
    private val clock: () -> Instant = Instant::now,
) {

    private val postingLock = Mutex()

    // when a send last proved a chat closed, and the chats a recheck brought back that have taken nothing since. in
    // memory alone, like the two below: a restart costs one more try
    private val refusedAt = ConcurrentHashMap<ChatRef, Instant>()
    private val unprovenChats: MutableSet<ChatRef> = ConcurrentHashMap.newKeySet()

    // tasks whose owner heard of a pause after a refused send: a group closed for every night would tell them nightly
    private val toldOfRefusal: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    // one-time tasks that had their turn while the chat refused it, by the slot it was for
    private val unheardFires = ConcurrentHashMap<Long, Instant>()

    private val fires = Semaphore(MAX_PARALLEL_FIRES)

    // conversations with a worker on them; what falls due there meanwhile is found again by a later tick
    private val firing: MutableSet<ConversationScope> = ConcurrentHashMap.newKeySet()

    // tasks whose check keeps failing. in memory alone: a restart only starts the count over
    private val failingChecks = ConcurrentHashMap<Long, FailingCheck>()

    /** A [command] failing since [since], [times] fires in a row; [told] once a turn wrote so and its history holds it. */
    private data class FailingCheck(val command: String, val since: Instant, val times: Int, val told: Boolean = false)

    // repeating tasks the model declines, how many fires in a row
    private val declinedTasks = ConcurrentHashMap<Long, Int>()

    private sealed interface Checked {

        data object NothingNew : Checked

        data class News(val output: String) : Checked

        data class Failed(val output: String, val how: String) : Checked

        data object SandboxAway : Checked
    }

    /** What the chat got from a fire: the turn's answer, nothing because the turn chose so, or a notice in its place. */
    private enum class Said { ANSWER, NOTHING, NOTICE }

    private sealed interface FireOutcome {

        data class Delivered(val outcome: DeliveryOutcome, val said: Said) : FireOutcome

        /** Nothing was delivered; [lasting] when running it again would fail the same way, [declined] for its content. */
        data class RunFailed(val lasting: Boolean, val declined: Boolean = false) : FireOutcome

        data object Stopped : FireOutcome
    }

    fun launchIn(scope: CoroutineScope): Job =
        scope.launch {
            log.info {
                "TaskScheduler started: pollInterval=${POLL_INTERVAL.inWholeSeconds}s " +
                        "maxLateness=${MAX_LATENESS.inWholeMinutes}m"
            }

            supervisorScope {
                launch {
                    repeatEvery(ACCESS_RECHECK_INTERVAL, { log.error(it) { "recheck of suspended chats failed" } }) {
                        recheckSuspendedGroups()
                    }
                }

                repeatEvery(POLL_INTERVAL, { log.error(it) { "task scheduler tick failed" } }) { tick(clock()) }
            }
        }

    suspend fun chatPostingChanged(chat: ChatRef, canPost: Boolean): List<ScheduledTask> = postingLock.withLock {
        chatPosting.update(chat, canPost)
        refusedAt.remove(chat)
        unprovenChats.remove(chat)
        log.info { "posting rights updated: chat=[$chat] canPost=[$canPost]" }

        if (canPost) {
            repo.resumeAfterChatAccess(chat, clock())
            emptyList()
        } else {
            repo.pauseForChatAccess(chat)
        }
    }

    // telegram does not announce every return: an update older than a day is gone when the bot comes back up, and
    // a group opened to its members again is no change of the bot's own membership.
    private suspend fun recheckSuspendedGroups() {
        for (chat in repo.groupsWithoutAccess()) {
            val postingAtStart = chatPosting[chat]
            val refusal = refusedAt[chat]

            // the last yes was proved wrong by a send, and another would buy one more turn nobody reads
            if (chat in unprovenChats && refusal != null && clock() < refusal.plusMillis(REFUSED_RECHECK_PAUSE.inWholeMilliseconds)) continue

            if (!membership.canPost(chat)) continue

            postingLock.withLock {
                // an update or a refused send that came meanwhile is newer than the answer
                if (chatPosting[chat] === postingAtStart && refusedAt[chat] == refusal) {
                    log.info { "chat=[$chat] takes the bot's messages again; resuming its scheduled tasks" }
                    chatPosting.update(chat, canPost = true)
                    unprovenChats += chat
                    repo.resumeAfterChatAccess(chat, clock())
                }
            }
        }
    }

    suspend fun notifyPausedTasks(tasks: List<ScheduledTask>) {
        for (task in tasks) {
            if (!accessPolicy.allows(task.scope.chat, task.scope.user)) continue

            val messages = Messages.of(task.language)

            runCatching {
                if (repo.isPausedForChatAccess(task.id)) {
                    delivery.notifyPrivately(task.scope.user, messages.taskGroupAccessLostNotice(task.id, task.title))
                }
            }.onFailure {
                it.rethrowIfCancellation()
                log.warn(it) { "failed to notify the owner of paused task id=[${task.id}]" }
            }
        }
    }

    private suspend fun CoroutineScope.tick(now: Instant) {
        repo.findDue(now)
            .groupBy { it.scope }
            .forEach { (conversation, due) ->
                if (firing.add(conversation)) launch { fireInOrder(conversation, due) }
            }
    }

    private suspend fun fireInOrder(conversation: ConversationScope, due: List<ScheduledTask>) {
        try {
            for (task in due) {
                runCatching { fires.withPermit { processOne(task.id, conversation.chat) } }
                    .onFailure {
                        it.rethrowIfCancellation()
                        log.error(it) { "failed to process task id=${task.id}" }
                    }
            }
        } finally {
            firing.remove(conversation)
        }
    }

    // a fire is a whole agent turn, so each task is judged by its row and the clock as they stand now;
    // otherwise a task behind a long fire would be judged late by the tick's time and moved to a past slot.
    private suspend fun processOne(id: Long, chat: ChatRef) {
        val now = clock()
        val postingAtStart = chatPosting[chat]

        val task =
            repo.findDue(id, now) ?: run {
                log.info { "task id=$id skipped: it is no longer due" }
                return
            }
        if (chatPosting[chat] !== postingAtStart) return

        if (postingAtStart?.canPost == false) {
            parkTasksOfUnreachableChat(chat, postingAtStart)
            return
        }

        // a task fires on its owner's behalf, so losing access must stop the work that runs without them too.
        if (!accessPolicy.allows(task.scope.chat, task.scope.user)) {
            skipDenied(task)
            return
        }

        if (ownerHasLeft(task)) {
            pauseForDepartedOwner(task)
            return
        }

        // a follow-up is the bot writing unasked, which a left-alone person was promised not to get. dropped
        // rather than held: asking how the exam went a week later is not checking back
        if (task.isHeldBy(leaveAlone, now)) {
            log.info { "task id=${task.id} skipped: a follow-up for ${task.scope}, who asked to be left alone" }
            rescheduleAfterFire(task)
            return
        }

        val latenessMillis = now.toEpochMilli() - task.nextFireAt.toEpochMilli()
        // one that already had its turn is not run again: the history holds an answer nobody saw, and its tools may
        // have changed things
        val missed = unheardFires.remove(task.id, task.nextFireAt) || latenessMillis > MAX_LATENESS.inWholeMilliseconds

        var movedOn = false

        // reschedule even when every attempt fails, or a persistent error would re-run the agent on every
        // tick.
        val fired =
            if (missed) {
                reportMissed(task, now)
            } else {
                runCatching {
                    checkAndFire(task) {
                        // a restart halfway through the delivery must not run the whole task again and post its
                        // beginning twice. a one-time task has no next slot to stand on, so it goes after
                        if (task.recurrence != Recurrence.Once && !movedOn) {
                            rescheduleAfterFire(task)
                            movedOn = true
                        }
                    }
                }
                    .getOrElse {
                        it.rethrowIfCancellation()
                        log.error(it) { "task id=${task.id} run failed; rescheduling" }

                        // moved on before the notice: one that cannot be moved is due again at the next tick, and would
                        // repeat the notice there
                        if (!movedOn) rescheduleAfterFire(task)
                        movedOn = true

                        FireOutcome.Delivered(notifyFailed(task), Said.NOTICE)
                    }
            }

        // a fire that had nothing to say never tried the chat, so it proves nothing about it
        if (fired.outcome == DeliveryOutcome.Handled && fired.said != Said.NOTHING && !task.deliverPrivately) unprovenChats.remove(chat)

        if (parkedBy(task, fired.outcome, postingAtStart)) {
            if (task.recurrence == Recurrence.Once) unheardFires[task.id] = task.nextFireAt
        } else if (!movedOn) {
            rescheduleAfterFire(task)
        }
    }

    private suspend fun checkAndFire(task: ScheduledTask, beforeDelivery: suspend () -> Unit): FireOutcome.Delivered {
        val command = task.check ?: return fire(task, check = null, beforeDelivery)

        return when (val checked = runCheck(task, command)) {
            Checked.NothingNew -> FireOutcome.Delivered(DeliveryOutcome.Handled, Said.NOTHING)
            Checked.SandboxAway -> FireOutcome.Delivered(notifySandboxAway(task), Said.NOTICE)
            is Checked.News -> fire(task, TurnInput.CheckRun(command, checked.output), beforeDelivery)
            is Checked.Failed -> fireRepair(task, command, checked, beforeDelivery)
        }
    }

    // a turn for a failed check, and then the check once more: whether it was repaired is asked of the check itself, since
    // a turn that gave up ends as quietly as one that repaired it and found nothing new
    private suspend fun fireRepair(
        task: ScheduledTask,
        command: String,
        failed: Checked.Failed,
        beforeDelivery: suspend () -> Unit,
    ): FireOutcome.Delivered {
        val failing =
            failingChecks[task.id]?.takeIf { it.command == command }?.let { it.copy(times = it.times + 1) }
                ?: FailingCheck(command, since = clock(), times = 1)
        failingChecks[task.id] = failing

        val since = formatFire(failing.since, task.timezone)
        val failure = TurnInput.CheckFailure(failed.how, failing.times, since, failing.told)
        val fired = fire(task, TurnInput.CheckRun(command, failed.output, failure), beforeDelivery)

        if (fired.said == Said.NOTICE || fired.outcome != DeliveryOutcome.Handled) return fired

        val told = failing.told || fired.said == Said.ANSWER
        failingChecks[task.id] = failing.copy(told = told)

        // read again: the turn may have changed the command, and the owner paused or deleted the task meanwhile
        val current = repo.findForUser(task.scope.user, task.id)?.takeUnless { it.paused } ?: return fired
        val currentCommand = current.check ?: return fired
        // one that passes ends the count
        val checked = runCheck(current, currentCommand)

        if (checked is Checked.Failed) {
            if (failing.times >= MAX_FAILURES_IN_A_ROW) return FireOutcome.Delivered(pauseAfterFailures(current, failing.times), Said.NOTICE)

            // a turn that rewrites the command and fails again has repaired nothing: counted by the command alone, a new
            // attempt at every fire would never reach the pause
            failingChecks[task.id] = failing.copy(command = currentCommand, told = told)
        }

        if (fired.said == Said.ANSWER) return fired

        return when (checked) {
            Checked.NothingNew -> fired
            Checked.SandboxAway -> FireOutcome.Delivered(notifySandboxAway(current), Said.NOTICE)
            is Checked.News -> fire(current, TurnInput.CheckRun(currentCommand, checked.output), beforeDelivery)
            is Checked.Failed -> FireOutcome.Delivered(notifyCheckFailed(current, since), Said.NOTICE)
        }
    }

    // only for a fault of the task's own, a broken check or a request the model declines: an outage of the model, the
    // sandbox or the bot passes by itself, and would leave everybody resuming their tasks by hand
    private suspend fun pauseAfterFailures(task: ScheduledTask, times: Int): DeliveryOutcome {
        // resumed, it starts counting over
        failingChecks.remove(task.id)
        declinedTasks.remove(task.id)

        if (!repo.pauseForUser(task.scope.user, task.id)) return DeliveryOutcome.Handled

        log.info { "task id=${task.id} paused: $times failures in a row" }

        return notifyAbout(task, Messages.of(task.language).taskPausedAfterFailuresNotice(task.id, task.title, times))
    }

    private suspend fun notifyCheckFailed(task: ScheduledTask, since: String): DeliveryOutcome =
        notifyAbout(task, Messages.of(task.language).taskCheckFailedNotice(task.id, task.title, since))

    private suspend fun notifySandboxAway(task: ScheduledTask): DeliveryOutcome =
        notifyAbout(task, Messages.of(task.language).taskSandboxAwayNotice(task.id, task.title))

    private suspend fun runCheck(task: ScheduledTask, command: String): Checked {
        val result =
            runCatching {
                // the server ends the command at its limit; the margin is for a server that never says so, since
                // the check holds one of the few places a fire has
                withTimeoutOrNull(CHECK_TIMEOUT + CHECK_MARGIN) {
                    sandboxClient?.sandboxOf(task.scope.user.personKey)?.runToEnd(command, CHECK_TIMEOUT, CHECK_OUTPUT_MAX_CHARS)
                }
            }
                .onFailure {
                    it.rethrowIfCancellation()
                    log.warn { "task id=${task.id} check: the sandbox refused it reason=[${it.message?.collapseWhitespaceAndCap(CHECK_REASON_MAX_CHARS)}]" }
                }
                .getOrNull()

        val failed =
            when (result?.status) {
                CommandStatus.COMPLETED -> if (result.exitCode == 0) null else "exit code ${result.exitCode ?: "unknown"}"
                CommandStatus.TIMED_OUT -> "stopped at its limit of ${CHECK_TIMEOUT.inWholeSeconds} seconds"

                else -> {
                    log.warn { "task id=${task.id} check: skipped, the sandbox did not run it status=[${result?.status}]" }
                    return Checked.SandboxAway
                }
            }

        log.info { "task id=${task.id} check: failed=[${failed.orEmpty()}] printed=${result.output.length} chars" }

        if (failed != null) return Checked.Failed(result.output, failed)

        failingChecks.remove(task.id)

        return if (result.output.isEffectivelyBlank()) Checked.NothingNew else Checked.News(result.output)
    }

    // the allowlist admits a listed group's every member, so somebody removed from it would keep reading it
    // through what they scheduled there. the deployment's owner is let in anywhere.
    private suspend fun ownerHasLeft(task: ScheduledTask): Boolean =
        !task.chatIsPrivate &&
                !accessPolicy.isOwner(task.scope.user) &&
                membership.hasLeft(task.scope.chat, task.scope.user)

    // paused rather than deleted: someone who comes back resumes it themselves
    private suspend fun pauseForDepartedOwner(task: ScheduledTask) {
        // a follow-up was the bot's own idea, which nobody would come back to resume
        if (task.selfInitiated) {
            log.info { "task id=${task.id} dropped: a follow-up for ${task.scope}, who is no longer there" }
            rescheduleAfterFire(task)
            return
        }

        if (!repo.pauseForUser(task.scope.user, task.id)) return

        log.info { "task id=${task.id} paused: ${task.scope.user} is no longer in chat=[${task.scope.chat}]" }
        delivery.notifyPrivately(task.scope.user, Messages.of(task.language).taskOwnerLeftNotice(task.id, task.title))
    }

    // whether [outcome] stopped the task where it stands: a paused one-time task keeps its slot, and resuming
    // moves a recurring one on.
    private suspend fun parkedBy(
        task: ScheduledTask,
        outcome: DeliveryOutcome,
        postingAtStart: ChatPosting.Change?,
    ): Boolean =
        when (outcome) {
            DeliveryOutcome.Handled -> false

            is DeliveryOutcome.Unreachable -> {
                parkTasksOfUnreachableChat(task.scope.chat, postingAtStart)
                // one that nobody saw stays overdue, to be reported as missed once the chat is back
                !outcome.begun
            }

            DeliveryOutcome.PrivateChatClosed -> parkedByClosedPrivateChat(task)
        }

    // a task that only writes privately has nowhere left to write, so it stops until its owner opens the
    // chat and resumes it; firing on would repeat this notice at every slot. one that was sent there by a
    // single turn's choice keeps its schedule, and the chat hears what an asking turn would have been told.
    private suspend fun parkedByClosedPrivateChat(task: ScheduledTask): Boolean {
        if (chatPosting[task.scope.chat]?.canPost == false) return true

        val messages = Messages.of(task.language)

        if (!task.deliverPrivately) {
            delivery.notify(task.destination, messages.privateBlockedNotice)
            return false
        }

        postingLock.withLock {
            if (chatPosting[task.scope.chat]?.canPost == false) return true

            repo.pauseForUser(task.scope.user, task.id)
        }
        log.warn { "task id=${task.id} paused: the private chat of ${task.scope.user} is closed to the bot" }
        delivery.notify(task.destination, messages.taskPrivateChatClosedNotice(task.id, task.title))

        return true
    }

    private suspend fun notifyAbout(task: ScheduledTask, text: String): DeliveryOutcome =
        if (task.deliverPrivately)
            delivery.notifyPrivately(task.scope.user, text)
        else
            delivery.notify(task.destination, text)

    // the schedule is kept and never reports a miss, so regaining access resumes the task without a backlog:
    // a recurring one moves past the denied fire, a one-time one waits in place.
    private suspend fun skipDenied(task: ScheduledTask) {
        val reason = accessPolicy.denialReason(task.scope.chat, task.scope.user)

        if (task.recurrence.nextAfter(task.nextFireAt, task.timezone) == null) {
            log.debug { "task id=${task.id} waits: ${task.scope} is $reason" }
            return
        }

        log.info { "task id=${task.id} skipped: ${task.scope} is $reason" }
        rescheduleAfterFire(task)
    }

    private suspend fun reportMissed(task: ScheduledTask, now: Instant): FireOutcome.Delivered {
        val scheduledLabel = formatFire(task.nextFireAt, task.timezone)

        log.warn {
            "task id=${task.id} missed (scheduledFor=$scheduledLabel, " +
                    "late by ${(now.toEpochMilli() - task.nextFireAt.toEpochMilli()) / 1000}s)"
        }

        // nobody set it, so nobody is waiting to hear that it did not come
        if (task.selfInitiated) return FireOutcome.Delivered(DeliveryOutcome.Handled, Said.NOTHING)

        return FireOutcome.Delivered(
            notifyAbout(task, Messages.of(task.language).taskMissedNotice(task.id, task.title, scheduledLabel)),
            Said.NOTICE,
        )
    }

    // what became of the answer, or of the notice standing in for it: a task that failed is still `Handled`.
    // [beforeDelivery] runs once there is an answer, ahead of sending it.
    private suspend fun fire(task: ScheduledTask, check: TurnInput.CheckRun?, beforeDelivery: suspend () -> Unit): FireOutcome.Delivered {
        for (attempt in 1..MAX_ATTEMPTS) {
            when (val fired = runAttempt(task, attempt, check, beforeDelivery)) {
                is FireOutcome.Delivered -> {
                    declinedTasks.remove(task.id)
                    return fired
                }

                FireOutcome.Stopped -> return FireOutcome.Delivered(reportStopped(task), Said.NOTICE)

                is FireOutcome.RunFailed ->
                    if (fired.lasting) {
                        log.error { "task id=${task.id} failed for a reason another attempt would meet again; nothing was delivered" }

                        return FireOutcome.Delivered(if (fired.declined) notifyDeclined(task) else notifyFailed(task), Said.NOTICE)
                    }
            }

            if (attempt < MAX_ATTEMPTS) {
                val backoff = RETRY_BACKOFF * attempt

                log.warn {
                    "task id=${task.id} attempt=$attempt/$MAX_ATTEMPTS failed; " +
                            "retrying in ${backoff.inWholeSeconds}s"
                }

                delay(backoff)
            }
        }

        log.error { "task id=${task.id} failed on all $MAX_ATTEMPTS attempts; nothing was delivered" }

        return FireOutcome.Delivered(notifyFailed(task), Said.NOTICE)
    }

    private suspend fun notifyDeclined(task: ScheduledTask): DeliveryOutcome {
        if (task.recurrence == Recurrence.Once) return notifyFailed(task)

        val times = declinedTasks.merge(task.id, 1, Int::plus) ?: 1

        return if (times < MAX_FAILURES_IN_A_ROW) notifyFailed(task) else pauseAfterFailures(task, times)
    }

    private suspend fun notifyFailed(task: ScheduledTask): DeliveryOutcome =
        notifyAbout(task, Messages.of(task.language).taskFailedNotice(task.id, task.title))

    // the bot can no longer post here (removed, blocked or muted). each task would run the whole agent only
    // to fail at the send, so the whole chat is parked at once.
    private suspend fun parkTasksOfUnreachableChat(chat: ChatRef, postingAtStart: ChatPosting.Change?) {
        val paused = postingLock.withLock {
            if (chatPosting[chat] !== postingAtStart) return

            log.warn { "chat=[$chat] is unreachable; pausing its scheduled tasks" }
            refusedAt[chat] = clock()
            repo.pauseForChatAccess(chat)
        }

        notifyPausedTasks(paused.filter { toldOfRefusal.add(it.id) })
    }

    // one full run. `RunFailed` means nothing was delivered, so it is safe to repeat; a failed delivery is
    // not retried, since part of the answer may be in the chat.
    private suspend fun runAttempt(
        task: ScheduledTask,
        attempt: Int,
        check: TurnInput.CheckRun?,
        beforeDelivery: suspend () -> Unit,
    ): FireOutcome {
        log.info {
            "firing task id=${task.id} ${task.scope} " +
                    "recurrence=[${task.recurrence.display}] attempt=$attempt/$MAX_ATTEMPTS"
        }

        val request = scheduledAgentRequest(task, attempt, chatProfileFor(task), check)

        // `/stop` cancels by conversation, and a fire shares the name with the user's own turns there;
        // without its own job the stop would reach the scheduler's loop and every later task.
        return runInOwnJob { fileMemory.forTurn { deliverTurn(task, request, beforeDelivery) } } ?: FireOutcome.Stopped
    }

    private suspend fun deliverTurn(task: ScheduledTask, request: AgentRequest, beforeDelivery: suspend () -> Unit): FireOutcome {
        // the agent answers its own failures with a canned reply, so the flag alone tells "did not run" from
        // a real answer.
        val result =
            runCatching { agentRunner.handleQueued(request) }
                .onFailure {
                    it.rethrowIfCancellation()
                    log.error(it) { "task id=${task.id} run failed" }
                }
                .getOrNull()
                ?: return FireOutcome.RunFailed(lasting = false)

        if (result.failed) return FireOutcome.RunFailed(lasting = result.failedForGood, declined = result.declined)

        beforeDelivery()

        val outcome =
            runCatching {
                delivery.deliver(
                    TurnDelivery(
                        result = result,
                        destination = task.destination,
                        recipient = task.scope.user,
                        language = task.language,
                        attribution = task.attribution,
                    ),
                )
            }.getOrElse {
                it.rethrowIfCancellation()

                log.error(it) { "task id=${task.id} fired but delivery failed; not retrying to avoid duplicates" }

                DeliveryOutcome.Handled
            }

        return FireOutcome.Delivered(outcome, if (result.outputs.isEmpty() && result.comment.isNullOrBlank()) Said.NOTHING else Said.ANSWER)
    }

    // matters most for a task: nobody waits to hear the chat refused, and the whole run is spent before the
    // first send would say so. what goes to the owner's private chat is not held to the group's limits.
    private suspend fun chatProfileFor(task: ScheduledTask): ChatProfile =
        when {
            task.chatIsPrivate -> ChatProfile.NONE
            task.deliverPrivately -> chatProfiles.of(task.scope.chat).copy(capabilities = ChatCapabilities.UNRESTRICTED)
            else -> chatProfiles.of(task.scope.chat)
        }

    // a fire the user stopped is not a failure and is not retried: the recurrence moves on as after a
    // delivery. `/stop` itself says nothing, so the notice is left to the stopped fire.
    private suspend fun reportStopped(task: ScheduledTask): DeliveryOutcome {
        log.info { "task id=${task.id} was stopped by its owner" }

        val outcome = notifyAbout(task, Messages.of(task.language).turnStoppedNotice)

        // their stop ends a one-time task whether or not the chat could be told
        return if (outcome.isUnreachable) DeliveryOutcome.Unreachable(begun = true) else outcome
    }

    // by the clock as it stands now: a fire may outlast its own interval, and a slot already past would fire at once
    private suspend fun rescheduleAfterFire(task: ScheduledTask) {
        val nextFire = task.recurrence.catchUpAfter(task.nextFireAt, task.timezone, clock())

        val moved =
            if (nextFire == null)
                repo.deleteFinished(task.id, task.nextFireAt)
            else
                repo.reschedule(task.id, task.nextFireAt, nextFire)

        if (!moved) {
            log.info { "task id=${task.id} was retimed or removed while it fired; its own schedule stands" }
        }
    }

    private companion object {
        val log = KotlinLogging.logger {}

        // a 30s tick is one cheap query and fine-grained enough for a reminder set for the next minute
        val POLL_INTERVAL = 30.seconds

        // a safety net under the membership updates, which bring a chat back at once
        val ACCESS_RECHECK_INTERVAL = 60.minutes

        // how long a chat that refused a send after a recheck let it back is not asked about again
        val REFUSED_RECHECK_PAUSE = 6.hours

        // how late a due task may still run. an hour covers a restart or short outage; later ones are
        // announced as missed rather than run out of place.
        val MAX_LATENESS = 60.minutes

        // a failed run delivered nothing, so a retry cannot duplicate output. few attempts and a short
        // backoff (30s, 60s), since a failing one holds its place and its conversation's other tasks.
        const val MAX_ATTEMPTS = 3

        // fires a task may fail in a row through a fault of its own before it is paused
        const val MAX_FAILURES_IN_A_ROW = 3

        // everyone's morning digests fall due in the same minute; the rest of `MAX_CONCURRENT_TURNS` stays with
        // people waiting for an answer
        const val MAX_PARALLEL_FIRES = 3
        val RETRY_BACKOFF = 30.seconds

        // a check fetches a page or two; one that takes longer holds a place other tasks wait for
        val CHECK_TIMEOUT = 2.minutes
        val CHECK_MARGIN = 30.seconds
        const val CHECK_OUTPUT_MAX_CHARS = 4_000
        const val CHECK_REASON_MAX_CHARS = 200
    }
}

/**
 * Whether [requests] hold this task back: a follow-up the bot set itself for a person whose leave-alone
 * request in its chat holds at [now], private or group. A task the person asked for fires.
 */
internal suspend fun ScheduledTask.isHeldBy(requests: LeaveAloneRepository?, now: Instant): Boolean {
    if (!selfInitiated || requests == null) return false

    return requests.activeUntil(scope.chat, scope.user, now) != null
}

/** The turn a due task runs, with no incoming message behind it. */
internal fun scheduledAgentRequest(
    task: ScheduledTask,
    attempt: Int,
    chatProfile: ChatProfile,
    check: TurnInput.CheckRun? = null,
): AgentRequest =
    AgentRequest(
        context = task.toRequestContext(chatProfile),
        input = TurnInput.ScheduledFire(task.title, task.recurrence.display, task.prompt, task.deliverPrivately, attempt, check),
        replyPrivately = task.deliverPrivately,
    )
