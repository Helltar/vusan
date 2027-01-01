package com.helltar.vusan.tasks

import io.github.oshai.kotlinlogging.KotlinLogging
import com.helltar.vusan.request.Language
import com.helltar.vusan.infra.Db.dbRead
import com.helltar.vusan.infra.Db.dbTransaction
import com.helltar.vusan.infra.tables.ScheduledTasksTable
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.ConversationScope
import com.helltar.vusan.request.UserRef
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.time.ZoneId

class TasksRepository {

    suspend fun create(task: NewScheduledTask): Long = dbTransaction { insert(task) }

    /**
     * Stores [task] unless its owner already has [limit] of its kind, which answers `null`. Counted in the same
     * write: one person's turns in two chats run side by side, and each would count before the other stores.
     */
    suspend fun createWithin(limit: Int, task: NewScheduledTask, now: Instant): Long? = dbTransaction {
        val owner = task.scope.user
        val held = if (task.selfInitiated) pendingFollowUps(owner, now) else tasksOf(owner, selfInitiated = false)

        if (held >= limit) null else insert(task)
    }

    private fun insert(task: NewScheduledTask): Long =
        ScheduledTasksTable
            .insertAndGetId {
                it[userId] = task.scope.user.id
                it[chatId] = task.scope.chat.id
                it[prompt] = task.prompt
                it[title] = task.title
                it[recurrence] = task.recurrence.serialize()
                it[timezone] = task.timezone.id
                it[nextFireAt] = task.nextFireAt
                it[creatorMessageId] = task.creatorMessageId
                it[creatorThreadId] = task.creatorThreadId
                it[creatorUsername] = task.creatorUsername
                it[creatorDisplayName] = task.creatorDisplayName
                it[chatIsPrivate] = task.chatIsPrivate
                it[language] = task.language.code
                it[selfInitiated] = task.selfInitiated
                it[deliverPrivately] = task.deliverPrivately
                it[pingOwner] = task.pingOwner
                it[checkCommand] = task.check
            }.value

    // [selfInitiated] null counts both.
    suspend fun countForUser(owner: UserRef, selfInitiated: Boolean? = null): Int = dbRead { tasksOf(owner, selfInitiated) }

    private fun tasksOf(owner: UserRef, selfInitiated: Boolean?): Int {
        var condition = ownedBy(owner)

        selfInitiated?.let { condition = condition and (ScheduledTasksTable.selfInitiated eq it) }

        return ScheduledTasksTable.selectAll().where { condition }.count().toInt()
    }

    /**
     * The bot's own follow-ups still to come for [owner] after [now], which have a limit apart from the user's tasks.
     * One suspended by loss of access or past its time is not counted: its chat may never take the bot back, and it
     * would hold its place for good. One the person paused is, or pausing would be a way around the limit.
     */
    suspend fun countPendingFollowUps(owner: UserRef, now: Instant): Int = dbRead { pendingFollowUps(owner, now) }

    private fun pendingFollowUps(owner: UserRef, now: Instant): Int =
        ScheduledTasksTable
            .selectAll()
            .where {
                ownedBy(owner) and
                        (ScheduledTasksTable.selfInitiated eq true) and
                        (ScheduledTasksTable.pausedForChatAccess eq false) and
                        (ScheduledTasksTable.nextFireAt greater now)
            }
            .count()
            .toInt()

    suspend fun listForUser(owner: UserRef, chat: ChatRef? = null): List<ScheduledTask> = dbRead {
        ScheduledTasksTable
            .selectAll()
            .where { taskCondition(owner, chat = chat) }
            .orderBy(ScheduledTasksTable.nextFireAt to SortOrder.ASC)
            .mapNotNull { it.readTaskOrNull() }
    }

    suspend fun findDue(now: Instant): List<ScheduledTask> = dbRead {
        ScheduledTasksTable
            .selectAll()
            .where { dueCondition(now) }
            .orderBy(ScheduledTasksTable.nextFireAt to SortOrder.ASC)
            .mapNotNull { it.readTaskOrNull() }
    }

    /**
     * One task as it stands, only while still due. A tick reads all due tasks at once and fires them in
     * sequence, so an owner can still pause, retime or delete a task waiting behind a long fire.
     */
    suspend fun findDue(id: Long, now: Instant): ScheduledTask? = dbRead {
        ScheduledTasksTable
            .selectAll()
            .where { (ScheduledTasksTable.id eq id) and dueCondition(now) }
            .firstOrNull()
            ?.readTaskOrNull()
    }

    suspend fun findForUser(owner: UserRef, id: Long, chat: ChatRef? = null): ScheduledTask? = dbRead {
        ScheduledTasksTable
            .selectAll()
            .where { taskCondition(owner, id, chat) }
            .firstOrNull()
            ?.readTaskOrNull()
    }

    suspend fun pauseForUser(owner: UserRef, id: Long, chat: ChatRef? = null): Boolean = dbTransaction {
        ScheduledTasksTable
            .update({ taskCondition(owner, id, chat) }) {
                it[paused] = true
                it[pausedForChatAccess] = false
            } > 0
    }

    suspend fun resumeForUser(
        owner: UserRef,
        id: Long,
        nextFireAt: Instant,
        chat: ChatRef? = null,
    ): Boolean = dbTransaction {
        ScheduledTasksTable
            .update({ taskCondition(owner, id, chat) }) {
                it[ScheduledTasksTable.nextFireAt] = nextFireAt
                it[paused] = false
                it[pausedForChatAccess] = false
            } > 0
    }

    suspend fun editForUser(
        owner: UserRef,
        original: ScheduledTask,
        edited: ScheduledTask,
        chat: ChatRef? = null,
    ): Boolean = dbTransaction {
        require(original.id == edited.id) { "original and edited task ids must match" }

        var condition = taskCondition(owner, original.id, chat)

        // a check goes only with a repeating schedule, which was judged by the row as read: an edit of the other half
        // from another chat would leave a one-time task that a quiet check deletes
        if (original.recurrence != edited.recurrence || original.check != edited.check) {
            condition = condition and
                    (ScheduledTasksTable.recurrence eq original.recurrence.serialize()) and
                    (ScheduledTasksTable.checkCommand eq original.check)
        }

        // only changed columns are written: [original] was read before the edit, and writing it back whole
        // would undo a reschedule that landed in between, dragging a renamed task back to its fired slot.
        ScheduledTasksTable
            .update({ condition }) {
                if (original.prompt != edited.prompt)
                    it[prompt] = edited.prompt

                if (original.title != edited.title)
                    it[title] = edited.title

                if (original.recurrence != edited.recurrence)
                    it[recurrence] = edited.recurrence.serialize()

                if (original.timezone != edited.timezone)
                    it[timezone] = edited.timezone.id

                if (original.nextFireAt != edited.nextFireAt)
                    it[nextFireAt] = edited.nextFireAt

                if (original.deliverPrivately != edited.deliverPrivately)
                    it[deliverPrivately] = edited.deliverPrivately

                if (original.pingOwner != edited.pingOwner)
                    it[pingOwner] = edited.pingOwner

                if (original.check != edited.check)
                    it[checkCommand] = edited.check
            } > 0
    }

    /** Pauses the chat's active tasks and returns the newly paused group tasks that deliver privately. */
    suspend fun pauseForChatAccess(chat: ChatRef): List<ScheduledTask> = dbTransaction {
        val active = inChat(chat) and (ScheduledTasksTable.paused eq false)
        val notify =
            ScheduledTasksTable.selectAll().where {
                active and (ScheduledTasksTable.chatIsPrivate eq false) and (ScheduledTasksTable.deliverPrivately eq true)
            }.mapNotNull { it.readTaskOrNull() }

        ScheduledTasksTable.update({ active }) {
            it[paused] = true
            it[pausedForChatAccess] = true
        }

        notify
    }

    /**
     * Restores only tasks suspended by loss of access, moving recurring tasks past missed slots. An elapsed
     * one-time task has no later slot and comes back overdue, for the scheduler to run late or report as missed.
     */
    suspend fun resumeAfterChatAccess(chat: ChatRef, now: Instant) = dbTransaction {
        val suspended = inChat(chat) and (ScheduledTasksTable.pausedForChatAccess eq true)

        ScheduledTasksTable
            .selectAll()
            .where { suspended }
            .mapNotNull { it.readTaskOrNull() }
            .forEach { task ->
                ScheduledTasksTable.update({ ScheduledTasksTable.id eq task.id }) {
                    it[pausedForChatAccess] = false
                    it[paused] = false
                    it[nextFireAt] = task.nextFireAfterResume(now) ?: task.nextFireAt
                }
            }
    }

    /** The groups with tasks suspended by loss of access. */
    suspend fun groupsWithoutAccess(): List<ChatRef> = dbRead {
        ScheduledTasksTable
            .select(ScheduledTasksTable.chatId)
            .where { (ScheduledTasksTable.pausedForChatAccess eq true) and (ScheduledTasksTable.chatIsPrivate eq false) }
            .withDistinct()
            .map { ChatRef(it[ScheduledTasksTable.chatId]) }
    }

    suspend fun isPausedForChatAccess(id: Long): Boolean = dbRead {
        ScheduledTasksTable
            .select(ScheduledTasksTable.id)
            .where { (ScheduledTasksTable.id eq id) and (ScheduledTasksTable.pausedForChatAccess eq true) }
            .any()
    }

    /**
     * Moves a fired task to [nextFireAt] and answers whether it was still the task that fired. [firedAt] is
     * the fire time the run started from: an owner who retimed the task during the turn meant it, so their
     * schedule is not overwritten.
     */
    suspend fun reschedule(id: Long, firedAt: Instant, nextFireAt: Instant): Boolean = dbTransaction {
        ScheduledTasksTable
            .update({ firedTaskCondition(id, firedAt) }) {
                it[ScheduledTasksTable.nextFireAt] = nextFireAt
            } > 0
    }

    /**
     * Removes a task that just fired for the last time, under the same condition as [reschedule]. Deleted
     * rather than disabled: `/tasks` never shows it and nothing reads it.
     */
    suspend fun deleteFinished(id: Long, firedAt: Instant): Boolean = dbTransaction {
        ScheduledTasksTable.deleteWhere { firedTaskCondition(id, firedAt) } > 0
    }

    suspend fun deleteForUser(owner: UserRef, id: Long, chat: ChatRef? = null): Boolean = dbTransaction {
        ScheduledTasksTable.deleteWhere { taskCondition(owner, id, chat) } > 0
    }

    private fun dueCondition(now: Instant): Op<Boolean> =
        (ScheduledTasksTable.paused eq false) and (ScheduledTasksTable.nextFireAt lessEq now)

    private fun firedTaskCondition(id: Long, firedAt: Instant): Op<Boolean> =
        (ScheduledTasksTable.id eq id) and (ScheduledTasksTable.nextFireAt eq firedAt)

    // a hand-edited row may hold a schedule nothing reads; firing on a guess would run at the wrong time, so
    // it stays due, is logged and skipped until fixed
    private fun ResultRow.readTaskOrNull(): ScheduledTask? =
        runCatching { toScheduledTask() }
            .onFailure { log.error(it) { "task id=${this[ScheduledTasksTable.id].value} cannot be read and is skipped" } }
            .getOrNull()

    private fun ResultRow.toScheduledTask(): ScheduledTask {
        val tz = ZoneId.of(this[ScheduledTasksTable.timezone])

        return ScheduledTask(
            id = this[ScheduledTasksTable.id].value,
            scope =
                ConversationScope(
                    user = UserRef(this[ScheduledTasksTable.userId]),
                    chat = ChatRef(this[ScheduledTasksTable.chatId]),
                ),
            prompt = this[ScheduledTasksTable.prompt],
            title = this[ScheduledTasksTable.title],
            recurrence =
                checkNotNull(Recurrence.parse(this[ScheduledTasksTable.recurrence])) {
                    "unreadable recurrence [${this[ScheduledTasksTable.recurrence]}]"
                },
            timezone = tz,
            creatorMessageId = this[ScheduledTasksTable.creatorMessageId],
            creatorThreadId = this[ScheduledTasksTable.creatorThreadId],
            creatorUsername = this[ScheduledTasksTable.creatorUsername],
            creatorDisplayName = this[ScheduledTasksTable.creatorDisplayName],
            chatIsPrivate = this[ScheduledTasksTable.chatIsPrivate],
            selfInitiated = this[ScheduledTasksTable.selfInitiated],
            deliverPrivately = this[ScheduledTasksTable.deliverPrivately],
            pingOwner = this[ScheduledTasksTable.pingOwner],
            check = this[ScheduledTasksTable.checkCommand],
            nextFireAt = this[ScheduledTasksTable.nextFireAt],
            paused = this[ScheduledTasksTable.paused],
            language = Language.fromCode(this[ScheduledTasksTable.language]),
        )
    }

    private fun taskCondition(
        owner: UserRef,
        id: Long? = null,
        chat: ChatRef? = null,
    ): Op<Boolean> {
        var condition = ownedBy(owner)

        id?.let { condition = condition and (ScheduledTasksTable.id eq it) }
        chat?.let { condition = condition and inChat(it) }

        return condition
    }

    companion object {
        // caps against a model scheduling in a loop: a morning brief, a weekly digest and a few reminders
        // fit, a runaway turn does not.
        const val MAX_TASKS_PER_USER = 10
        const val MAX_FOLLOW_UPS_PER_USER = 3

        private val log = KotlinLogging.logger {}
    }
}

private fun ownedBy(owner: UserRef): Op<Boolean> =
    ScheduledTasksTable.userId eq owner.id

private fun inChat(chat: ChatRef): Op<Boolean> =
    ScheduledTasksTable.chatId eq chat.id
