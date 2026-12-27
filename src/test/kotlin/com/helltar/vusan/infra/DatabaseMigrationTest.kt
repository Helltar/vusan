package com.helltar.vusan.infra

import com.helltar.vusan.grouplog.GroupLogRepository
import com.helltar.vusan.request.Language
import com.helltar.vusan.request.testChat
import com.helltar.vusan.request.testScope
import com.helltar.vusan.request.testUser
import com.helltar.vusan.tasks.NewScheduledTask
import com.helltar.vusan.tasks.Recurrence
import com.helltar.vusan.tasks.TasksRepository
import java.security.MessageDigest
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DatabaseMigrationTest {

    @Test
    fun `a fresh database is created at the current schema version`() = withTempDb { dbPath ->
        runBlocking {
            Db.connect(dbPath)
            Db.disconnect()
        }

        assertEquals(Schema.VERSION, userVersion(dbPath))

        val tables = tableNames(dbPath)
        Schema.tables.forEach { assertTrue(it.tableName in tables, "tables were $tables") }
        assertTrue("summarized_through_message_id" in tableColumns(dbPath, "conversations"))
    }

    // the unversioned shape: everything written before schema versions existed.
    @Test
    fun `a database from before versioned schemas is refused, not reshaped`() = withTempDb { dbPath ->
        createLegacyScheduledTasksTable(dbPath)

        val failure = assertFailsWith<IllegalStateException> { runBlocking { Db.connect(dbPath) } }

        assertContains(failure.message.orEmpty(), "by hand")
        assertEquals(0, userVersion(dbPath))
        // nothing was created beside it, so the database is still exactly what the operator must move
        assertEquals(setOf("scheduled_tasks"), tableNames(dbPath).filterNot { it.startsWith("sqlite_") }.toSet())
    }

    // stored in the JVM's zone before, and in UTC since: the instant has to come out the same
    @Test
    fun `a time written in the local zone is the same instant after the move`() = withTempDb { dbPath ->
        val before = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Kyiv"))

        try {
            runBlocking {
                Db.connect(dbPath)
                Db.disconnect()
            }

            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { connection ->
                connection.createStatement().use {
                    it.execute("INSERT INTO group_log (chat_id, message_id, kind, text, sent_at) VALUES (-100, 1, 'text', 'winter', '2026-12-01 12:00:00.250')")
                    it.execute("INSERT INTO group_log (chat_id, message_id, kind, text, sent_at) VALUES (-100, 2, 'text', 'summer', '2026-07-01 12:00:00.000')")
                    it.execute("INSERT INTO telegram_chat_sticker_sets (chat_id, set_name, last_seen_at) VALUES (-100, 'cats', '2026-12-01 12:00:00.000')")
                    it.execute("DROP INDEX group_log_sent_at")
                    it.execute("ALTER TABLE scheduled_tasks DROP COLUMN check_command")
                }
            }
            stampUserVersion(dbPath, 16)

            runBlocking {
                Db.connect(dbPath)
                val log = GroupLogRepository()

                assertEquals(Instant.parse("2026-12-01T10:00:00.250Z"), log.findMessage(testChat(-100), 1)?.sentAt)
                assertEquals(Instant.parse("2026-07-01T09:00:00Z"), log.findMessage(testChat(-100), 2)?.sentAt)

                // another zone reads the same instants from here on
                TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
                assertEquals(Instant.parse("2026-07-01T09:00:00Z"), log.firstMessageAt(testChat(-100)))
                Db.disconnect()
            }
        } finally {
            TimeZone.setDefault(before)
        }
    }

    @Test
    fun `a database newer than this build is refused`() = withTempDb { dbPath ->
        runBlocking {
            Db.connect(dbPath)
            Db.disconnect()
        }

        stampUserVersion(dbPath, Schema.VERSION + 1)

        val failure = assertFailsWith<IllegalStateException> { runBlocking { Db.connect(dbPath) } }

        assertContains(failure.message.orEmpty(), "newer")
        assertEquals(Schema.VERSION + 1, userVersion(dbPath))
    }

    @Test
    fun `a database older than the first step is refused, not reshaped`() = withTempDb { dbPath ->
        createSnapshot(dbPath, Schema.oldestStepped)
        stampUserVersion(dbPath, Schema.oldestStepped - 1)
        val before = shape(dbPath)

        val failure = assertFailsWith<IllegalStateException> { runBlocking { Db.connect(dbPath) } }

        assertContains(failure.message.orEmpty(), "by hand")
        assertEquals(Schema.oldestStepped - 1, userVersion(dbPath))
        assertEquals(before, shape(dbPath))
    }

    // a deployed database has already run a released step, so a statement that drifts into a later step runs
    // there a second time, and one edited in place never runs at all. moving every step in order ends in the
    // same shape either way, which is why only the text itself can be held to
    @Test
    fun `a released step is the text it was released as`() {
        val released =
            mapOf(
                5 to "e07bdf5cf24efbf6736061b22d2c42f852d285d3a483086d36b6c5bb08173855",
                6 to "d27f3ada0a2211906cf7941c047fb0b7003d65128f593ccb57931235a200f164",
                7 to "53aaf34146cb4196575bf60ea0928eb35947234ef5362dea301cd1c16ff23c95",
                8 to "378ba9713d5704e9b93731a03b7a50c887280468786262c6c805bb2914198235",
                9 to "786364a2a0a64adff182f7234e93a7180b78505ce13e0e78d1e6404fe53d931e",
                10 to "695e418380b9735f4f043b4f8be271b9db8b53a8e70badfdc5be147895efe42d",
                11 to "642d4bcce8a55b655e002e1ed85452a1afbba07ee168c3b5de6e2ca7b2d584e4",
                12 to "b600d0b21a333ff40c636b8dcfbe992a81c4a606c0e75fc3fafbf288c9901ce9",
                13 to "55f27e910c941b3ae659084238b4e0cf6f44da28319aefbb9d47c63cd36cafc2",
                14 to "092dce8beca5de94c282ff09eb3d3fe63f5ab2e32498d436ada4fdad3ccc5f99",
                15 to "a216fd6aa84093143c03441e28df6fc5a45afbdde12d31b7bf46e51ea20e3f9c",
                16 to "6b24bab4200716548573abf8f6fae5d7d10b63344fe53b7b93d23799dfd6c907",
                17 to "ae670921973c20661acf88d1c927503e6997e11a3ff1eb7baf99b2b0105c3f73",
                18 to "0d1afd2b0db8789aca4718ca8a2d537e6bd5ed5fd45281958ee80909e43dd9de",
                19 to "ab3f1222cd9b818ec994a4b337f9506da6b0e2a7d8a04bc61b470af2d0ec71d2",
            )

        assertEquals(released.keys, Schema.steps.keys, "a new step is pinned here by the change that ships it")

        released.forEach { (version, digest) ->
            val text = Schema.steps.getValue(version).joinToString("\n")
            val actual = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

            assertEquals(digest, actual, "step $version is not the text it was released as")
        }
    }

    @Test
    fun `every version from the oldest stepped one up to this build has its step`() {
        assertEquals((Schema.oldestStepped + 1..Schema.VERSION).toList(), Schema.steps.keys.sorted())
    }

    // a database moved forward ends in exactly the shape a fresh one gets; the oldest snapshot walks every
    // step.
    @Test
    fun `an older database moved forward has the shape of a fresh one and keeps its rows`() = withTempDb { dbPath ->
        val freshPath = dbPath.replace("vusan.db", "fresh.db")
        runBlocking {
            Db.connect(freshPath)
            Db.disconnect()
        }

        createSnapshot(dbPath, Schema.oldestStepped)
        withStatement(dbPath) {
            it.execute("INSERT INTO memories (platform, scope, owner_id, content) VALUES ('TELEGRAM', 'USER', '100', 'likes tea')")
        }
        stampUserVersion(dbPath, Schema.oldestStepped)

        runBlocking {
            Db.connect(dbPath)
            Db.disconnect()
        }

        assertEquals(Schema.VERSION, userVersion(dbPath))
        assertEquals(shape(freshPath), shape(dbPath))
        assertEquals(1, withStatement(dbPath) { st -> st.executeQuery("SELECT count(*) FROM memories").use { it.getInt(1) } })

        val snapshotPath = dbPath.replace("vusan.db", "snapshot.db")
        createSnapshot(snapshotPath, Schema.oldestStepped)

        val copy = "$dbPath.schema-${Schema.oldestStepped}"
        assertEquals(Schema.oldestStepped, userVersion(copy))
        assertEquals(shape(snapshotPath), shape(copy))
    }

    @Test
    fun `messages logged before the search index existed are found once it is built`() = withTempDb { dbPath ->
        createSnapshot(dbPath, Schema.oldestStepped)
        withStatement(dbPath) {
            it.execute(
                "INSERT INTO group_log (platform, chat_id, message_id, kind, text, sent_at) " +
                        "VALUES ('TELEGRAM', '-100', '1', 'text', 'Train tickets for friday', '2026-08-04 12:00:00.000000')",
            )
        }
        stampUserVersion(dbPath, Schema.oldestStepped)

        runBlocking {
            Db.connect(dbPath)
            Db.disconnect()
        }

        val found =
            withStatement(dbPath) { statement ->
                statement.executeQuery("SELECT rowid FROM group_log_fts WHERE group_log_fts MATCH '\"ticket\"*'").use { rows ->
                    buildList { while (rows.next()) add(rows.getLong(1)) }
                }
            }

        assertEquals(1, found.size)
    }

    @Test
    fun `a task's language stored as a constant name is moved to its code`() = withTempDb { dbPath ->
        createSnapshot(dbPath, Schema.oldestStepped)
        withStatement(dbPath) { statement ->
            listOf("'UKRAINIAN'", "'RUSSIAN'", "'ENGLISH'", "'SPANISH'", "'KLINGON'", "NULL").forEach { language ->
                statement.execute(
                    "INSERT INTO scheduled_tasks (platform, user_id, chat_id, prompt, recurrence, timezone, " +
                            "next_fire_at, language) VALUES ('TELEGRAM', '100', '-200', 'post the digest', 'once', " +
                            "'UTC', '2026-07-28 08:00:00.000', $language)",
                )
            }
        }
        stampUserVersion(dbPath, Schema.oldestStepped)

        runBlocking {
            Db.connect(dbPath)
            Db.disconnect()
        }

        val languages =
            withStatement(dbPath) { statement ->
                statement.executeQuery("SELECT language FROM scheduled_tasks ORDER BY id").use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }
                }
            }

        assertEquals(listOf("uk", "ru", "en", "es", null, null), languages)
    }

    @Test
    fun `a migrated pause with no recorded cause stays paused after a rejoin`() = withTempDb { dbPath ->
        createSnapshot(dbPath, Schema.oldestStepped)
        withStatement(dbPath) { statement ->
            statement.execute(
                "INSERT INTO scheduled_tasks (platform, user_id, chat_id, prompt, recurrence, timezone, " +
                        "next_fire_at, paused) VALUES ('TELEGRAM', '100', '-200', 'run the digest', 'once', " +
                        "'UTC', '2026-07-28 08:00:00.000000', 1)",
            )
        }
        stampUserVersion(dbPath, Schema.oldestStepped)

        runBlocking {
            Db.connect(dbPath)
            try {
                val tasks = TasksRepository()
                tasks.resumeAfterChatAccess(testChat(-200), Instant.parse("2026-07-28T07:00:00Z"))
                assertTrue(tasks.listForUser(testUser(100)).single().paused)
            } finally {
                Db.disconnect()
            }
        }
    }

    // ids written as text come back as the numbers they were, and a deleted task's id is never handed out again:
    // an old `/tasks` keyboard still names it.
    @Test
    fun `ids stored as text are read back as numbers and the task counter is kept`() = withTempDb { dbPath ->
        createSnapshot(dbPath, Schema.oldestStepped)
        withStatement(dbPath) { statement ->
            statement.execute(
                "INSERT INTO scheduled_tasks (id, platform, user_id, chat_id, prompt, recurrence, timezone, next_fire_at, " +
                        "creator_message_id) VALUES (1, 'TELEGRAM', '100', '-200', 'run the digest', 'once', 'UTC', " +
                        "'2026-07-28 08:00:00.000000', '41'), (7, 'TELEGRAM', '100', '-200', 'gone', 'once', 'UTC', " +
                        "'2026-07-28 08:00:00.000000', NULL)",
            )
            statement.execute("DELETE FROM scheduled_tasks WHERE id = 7")
            statement.execute(
                "INSERT INTO group_log (platform, chat_id, message_id, sender_id, kind, text, sent_at) " +
                        "VALUES ('TELEGRAM', '-200', '12', '100', 'text', 'Train tickets for friday', '2026-08-04 12:00:00.000000')",
            )
        }
        stampUserVersion(dbPath, Schema.oldestStepped)

        runBlocking {
            Db.connect(dbPath)
            try {
                val tasks = TasksRepository()
                val kept = tasks.listForUser(testUser(100)).single()

                assertEquals(testChat(-200), kept.scope.chat)
                assertEquals(41, kept.creatorMessageId)
                assertEquals(8L, tasks.create(newTask()))

                val logged = assertNotNull(GroupLogRepository().findMessage(testChat(-200), 12))
                assertEquals(100L, logged.senderId)
            } finally {
                Db.disconnect()
            }
        }
    }

    @Test
    fun `a step that fails leaves the database as it was found`() = withTempDb { dbPath ->
        createSnapshot(dbPath, Schema.oldestStepped)
        // the first step's table already exists, so that step cannot run
        val firstCreated = Schema.steps.getValue(Schema.oldestStepped + 1).firstNotNullOf(::createdTable)
        withStatement(dbPath) { it.execute("CREATE TABLE $firstCreated (x TEXT)") }
        stampUserVersion(dbPath, Schema.oldestStepped)
        val before = shape(dbPath)

        assertFailsWith<Exception> { runBlocking { Db.connect(dbPath) } }

        assertEquals(Schema.oldestStepped, userVersion(dbPath))
        assertEquals(before, shape(dbPath))
    }

    @Test
    fun `a database already at this version is opened as it stands`() = withTempDb { dbPath ->
        runBlocking {
            Db.connect(dbPath)
            val tasks = TasksRepository()
            tasks.create(newTask())
            Db.disconnect()

            Db.connect(dbPath)
            assertEquals(1, tasks.countForUser(testUser(100)))
            Db.disconnect()
        }

        assertEquals(Schema.VERSION, userVersion(dbPath))
    }

    private fun newTask() =
        NewScheduledTask(
            scope = testScope(userId = 100, chatId = -200),
            prompt = "post the digest",
            title = "digest",
            recurrence = Recurrence.Once,
            timezone = ZoneId.of("UTC"),
            nextFireAt = Instant.parse("2026-07-28T08:00:00Z"),
            creatorThreadId = null,
            creatorMessageId = 41,
            creatorUsername = "tester",
            creatorDisplayName = "Test User",
            chatIsPrivate = false,
            language = Language.ENGLISH,
        )

    private fun withTempDb(block: (dbPath: String) -> Unit) {
        val tempDir = Files.createTempDirectory("vusan-database-schema-test")

        try {
            block(tempDir.resolve("vusan.db").toString())
        } finally {
            runBlocking { Db.disconnect() }
            tempDir.toFile().deleteRecursively()
        }
    }

    // the frozen schema a release of that version created, as `.schema` printed it
    private fun createSnapshot(dbPath: String, version: Int) {
        val ddl = checkNotNull(javaClass.getResource("/schema/$version.sql")) { "no snapshot of schema $version" }.readText()

        withStatement(dbPath) { statement ->
            ddl.split(";\n").filter { it.isNotBlank() }.forEach(statement::execute)
        }
    }

    private fun createdTable(sql: String): String? =
        Regex("""^CREATE TABLE (\w+)""").find(sql)?.groupValues?.get(1)

    // a table as the code sees it: columns, indices and foreign keys, not the stored CREATE text, which
    // SQLite keeps as typed (a table rebuilt and renamed reads `CREATE TABLE IF NOT EXISTS "name"` with the
    // same shape).
    private fun shape(dbPath: String): Map<String, List<String>> =
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { connection ->
            fun rows(sql: String, vararg columns: String): List<String> =
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rs ->
                        buildList { while (rs.next()) add(columns.joinToString("|") { rs.getString(it).orEmpty() }) }
                    }
                }

            // a trigger has no shape to read back but its text, which both paths take from the same SQL
            val triggers = mapOf("triggers" to rows("SELECT name, sql FROM sqlite_master WHERE type = 'trigger' ORDER BY name", "name", "sql"))

            triggers + rows("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'", "name")
                .associateWith { table ->
                    val indices = rows("PRAGMA index_list(`$table`)", "name", "unique", "origin", "partial").map { index ->
                        val name = index.substringBefore('|')
                        index + "|" + rows("PRAGMA index_info(`$name`)", "name").joinToString(",")
                    }

                    rows("PRAGMA table_xinfo(`$table`)", "cid", "name", "type", "notnull", "dflt_value", "pk") +
                            indices.sorted() +
                            rows("PRAGMA foreign_key_list(`$table`)", "table", "from", "to")
                }
        }

    private fun userVersion(dbPath: String): Int =
        readPragma(dbPath, "user_version")

    private fun stampUserVersion(dbPath: String, version: Int) {
        withStatement(dbPath) { it.execute("PRAGMA user_version = $version") }
    }

    private fun readPragma(dbPath: String, pragma: String): Int =
        withStatement(dbPath) { statement ->
            statement.executeQuery("PRAGMA $pragma").use { if (it.next()) it.getInt(1) else 0 }
        }

    private fun <T> withStatement(dbPath: String, block: (java.sql.Statement) -> T): T =
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { connection ->
            connection.createStatement().use(block)
        }

    // a database from before schema versions: real tables, `user_version` still 0.
    private fun createLegacyScheduledTasksTable(dbPath: String) {
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE scheduled_tasks (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        platform VARCHAR(16) NOT NULL,
                        user_id VARCHAR(64) NOT NULL,
                        chat_id VARCHAR(64) NOT NULL,
                        title VARCHAR(200),
                        prompt TEXT NOT NULL,
                        recurrence VARCHAR(100) NOT NULL,
                        timezone VARCHAR(64) NOT NULL,
                        next_fire_at TEXT NOT NULL,
                        enabled BOOLEAN NOT NULL DEFAULT 1,
                        created_at TEXT NOT NULL,
                        chat_is_private BOOLEAN NOT NULL DEFAULT 1,
                        language VARCHAR(16),
                        creator_message_id BIGINT,
                        creator_username VARCHAR(64),
                        creator_display_name VARCHAR(200)
                    )
                    """.trimIndent(),
                )
            }
        }
    }

    private fun tableColumns(dbPath: String, table: String): Set<String> =
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA table_info(`$table`)").use { rows ->
                    buildSet {
                        while (rows.next()) add(rows.getString("name"))
                    }
                }
            }
        }

    private fun tableNames(dbPath: String): Set<String> =
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rows ->
                    buildSet {
                        while (rows.next()) add(rows.getString("name"))
                    }
                }
            }
        }
}
