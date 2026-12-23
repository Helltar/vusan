package com.helltar.vusan.infra

import com.helltar.vusan.infra.tables.STORED_TIME
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import org.sqlite.SQLiteConnection
import org.sqlite.Function as SqliteFunction

private data class DbConnectionSpec(val url: String, val absolutePath: Path) {

    companion object {
        fun of(databasePath: String): DbConnectionSpec {
            val absolutePath = Path.of(databasePath).toAbsolutePath().normalize()

            return DbConnectionSpec(url = "jdbc:sqlite:$absolutePath", absolutePath = absolutePath)
        }
    }
}

/**
 * The one way into the SQLite file: [dbTransaction] for anything that writes, [dbRead] for what only reads.
 *
 * SQLite takes one writer at a time, and its own wait for the write lock is a retry loop with growing
 * sleeps, not a queue: under a burst of writers one of them can lose every round until `busy_timeout`
 * runs out. So writers queue here instead, in a fair [Mutex], on a single pooled connection that opens each
 * transaction with `BEGIN IMMEDIATE`; SQLite never sees two writers from this process. Readers do not take
 * part: in WAL mode they read their own snapshot beside the writer, on a pool of connections that refuse
 * to write (`query_only`), so a write sent the wrong way fails loudly instead of slipping past the queue.
 *
 * The pools keep their connections open. Without that every transaction opened the file afresh, and
 * whichever closed last folded the WAL back and deleted it under an exclusive lock, again and again.
 */
object Db {
    private const val SCHEMA_LABEL = "schema version ${Schema.VERSION}"
    private const val READERS = 4
    private const val BUSY_TIMEOUT_MILLIS = 5_000

    // times from before schema 18: any number of fraction digits, or none
    private val LOCAL_TIME =
        DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
            .toFormatter()

    private val log = KotlinLogging.logger {}
    private val connectMutex = Mutex()
    private val writeMutex = Mutex()

    @Volatile
    private var connected: Connected? = null

    suspend fun connect(databasePath: String) {
        val requestedSpec = DbConnectionSpec.of(databasePath)

        connectMutex.withLock {
            val current = connected

            if (current != null) {
                check(current.spec == requestedSpec) {
                    "Database is already connected to ${current.spec.absolutePath}, " +
                            "refusing reconnect to ${requestedSpec.absolutePath}"
                }

                return
            }

            requestedSpec.absolutePath.parent?.createDirectories()

            val writerPool = pool(requestedSpec, name = "db-writer", size = 1, writes = true)

            val opened =
                runCatching {
                    // readers open only once the schema is in place, so none can read a half-moved database
                    val writer = Database.connect(writerPool)
                    withContext(Dispatchers.IO) { suspendTransaction(writer) { prepareSchema(requestedSpec.absolutePath) } }
                    val readerPool = pool(requestedSpec, name = "db-reader", size = READERS, writes = false)
                    Connected(requestedSpec, writerPool, readerPool, writer, Database.connect(readerPool))
                }.onFailure { writerPool.close() }.getOrThrow()

            connected = opened
        }
    }

    /**
     * Creates an empty database at [Schema.VERSION], accepts one already there, moves an older one through
     * [Schema.steps], and refuses the rest.
     *
     * The shape lives in `PRAGMA user_version` in the file header, `0` until stamped. Every step runs in this
     * one transaction with its stamp, so a failure leaves the database as found; a copy is kept beside it
     * first anyway. A version older than the first step, `0` with tables, or newer than this build is left
     * untouched and named in the error: a schema half one version and half another is how rows go missing
     * quietly.
     */
    private fun JdbcTransaction.prepareSchema(path: Path) {
        val found = userVersion()

        if (found == Schema.VERSION) return

        if (found == 0 && isEmpty()) {
            SchemaUtils.create(tables = Schema.tables.toTypedArray())
            Schema.fullText.forEach { sql -> rawStatement { it.execute(sql) } }
            stampUserVersion(Schema.VERSION)
            log.info { "created a fresh database at $SCHEMA_LABEL" }
            return
        }

        check(found < Schema.VERSION) {
            "Database at $path is schema version $found, newer than the $SCHEMA_LABEL this build knows. " +
                    "Run the build that matches it."
        }

        check(found >= Schema.oldestStepped) {
            "Database at $path is schema version $found, older than this build moves forward " +
                    "(${Schema.oldestStepped} and later). Move it across by hand into a fresh database and stamp it " +
                    "with `PRAGMA user_version = ${Schema.VERSION}`, or run the build that matches it."
        }

        val copy = keepCopy(path, found)
        lendLocalToUtc()

        for (version in found + 1..Schema.VERSION) {
            Schema.steps.getValue(version).forEach { sql -> rawStatement { it.execute(sql) } }
            stampUserVersion(version)
        }

        log.info { "moved the database from schema version $found to ${Schema.VERSION}, the old one kept at $copy" }
    }

    // for the step that moved stored times off the JVM's zone. the hour a clock change repeats is ambiguous and is
    // read as its first pass; a value it cannot read fails the move, which leaves the database as found
    private fun JdbcTransaction.lendLocalToUtc() {
        val sqlite = (connection.connection as Connection).unwrap(SQLiteConnection::class.java)

        SqliteFunction.create(
            sqlite,
            "local_to_utc",
            object : SqliteFunction() {
                override fun xFunc() {
                    val stored = value_text(0) ?: return result()
                    val instant = LocalDateTime.parse(stored, LOCAL_TIME).atZone(ZoneId.systemDefault()).toInstant()

                    result(STORED_TIME.format(instant.atOffset(ZoneOffset.UTC)))
                }
            },
        )
    }

    // VACUUM INTO cannot run in a transaction, so the copy uses its own connection; it folds the WAL in,
    // which copying the file would miss. a copy left by an earlier failed start is the same database.
    private fun keepCopy(path: Path, version: Int): Path {
        val copy = path.resolveSibling("${path.fileName}.schema-$version")

        if (!copy.exists()) {
            DriverManager.getConnection("jdbc:sqlite:$path").use { connection ->
                connection.createStatement().use {
                    it.execute("VACUUM INTO '${copy.toString().replace("'", "''")}'")
                }
            }
        }

        return copy
    }

    // through the transaction's own connection rather than `exec`: sqlite takes a pragma write only from a
    // plain statement and silently ignores Exposed's prepared one, which would leave every start thinking the
    // database was never stamped.
    private fun JdbcTransaction.userVersion(): Int =
        rawStatement { statement ->
            statement.executeQuery("PRAGMA user_version").use { if (it.next()) it.getInt(1) else 0 }
        }

    private fun JdbcTransaction.stampUserVersion(version: Int) {
        // the value is this build's own constant, never input
        rawStatement { it.execute("PRAGMA user_version = $version") }
    }

    private fun JdbcTransaction.isEmpty(): Boolean =
        rawStatement { statement ->
            statement
                .executeQuery("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")
                .use { !it.next() || it.getInt(1) == 0 }
        }

    private fun <T> JdbcTransaction.rawStatement(block: (Statement) -> T): T =
        (connection.connection as Connection).createStatement().use(block)

    /**
     * Folds the write-ahead log into the database and empties it, after an erasure: until then the WAL still
     * holds the pages as they were before the delete. In the writers' queue, on the writer's connection
     * outside a transaction, as a checkpoint cannot run in one; a reader still in the WAL leaves part of it
     * for the next checkpoint, which is logged.
     */
    suspend fun checkpoint() {
        val current = checkNotNull(connected) { "Database is not connected" }

        writeMutex.withLock {
            withContext(Dispatchers.IO) {
                current.writerPool.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { rows ->
                            if (rows.next() && rows.getInt(1) != 0) log.warn { "the WAL checkpoint after an erasure was blocked by a reader" }
                        }
                    }
                }
            }
        }
    }

    suspend fun disconnect() {
        connectMutex.withLock {
            val current = connected ?: return
            connected = null
            TransactionManager.closeAndUnregister(current.reader)
            TransactionManager.closeAndUnregister(current.writer)
            current.readerPool.close()
            current.writerPool.close()
        }
    }

    /**
     * Runs [block] as a write transaction, after every write queued before it. The block cannot suspend, so
     * the queue is never held across a network call or a nested transaction.
     */
    suspend fun <T> dbTransaction(block: JdbcTransaction.() -> T): T {
        val current = checkNotNull(connected) { "Database is not connected" }

        return writeMutex.withLock {
            withContext(Dispatchers.IO) { suspendTransaction(current.writer) { block() } }
        }
    }

    /**
     * Runs [block] as a read transaction beside any write, seeing what was committed when it began. A write
     * in it fails: the connection is `query_only`.
     */
    suspend fun <T> dbRead(block: JdbcTransaction.() -> T): T {
        val current = checkNotNull(connected) { "Database is not connected" }

        // exposed's JDBC suspendTransaction runs blocking driver calls on the caller's dispatcher
        return withContext(Dispatchers.IO) { suspendTransaction(current.reader) { block() } }
    }

    // the pragmas are driver properties, applied once when a connection opens. synchronous=NORMAL trims
    // fsyncs without losing a committed transaction in WAL mode. secure_delete zeroes a deleted row rather
    // than leaving it in a free page, so what the owner had forgotten cannot be read back out of the file.
    // busy_timeout is left only for other processes, such as a backup reading the file.
    private fun pool(spec: DbConnectionSpec, name: String, size: Int, writes: Boolean): HikariDataSource =
        HikariDataSource(
            HikariConfig().apply {
                poolName = name
                jdbcUrl = spec.url
                maximumPoolSize = size
                addDataSourceProperty("journal_mode", "WAL")
                addDataSourceProperty("synchronous", "NORMAL")
                addDataSourceProperty("busy_timeout", BUSY_TIMEOUT_MILLIS.toString())
                addDataSourceProperty("secure_delete", "true")

                if (writes) {
                    addDataSourceProperty("transaction_mode", "IMMEDIATE")
                } else {
                    connectionInitSql = "PRAGMA query_only = ON"
                }
            },
        )

    private class Connected(
        val spec: DbConnectionSpec,
        val writerPool: HikariDataSource,
        val readerPool: HikariDataSource,
        val writer: Database,
        val reader: Database,
    )
}
