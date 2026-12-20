package io.github.kdataexpectations.trino

import io.github.kdataexpectations.core.BoundValue
import io.github.kdataexpectations.core.CompiledPlan
import io.github.kdataexpectations.core.ExecutionHandle
import io.github.kdataexpectations.core.QueryResult
import io.github.kdataexpectations.core.RemainingBudget
import io.github.kdataexpectations.core.ResultShape
import io.github.kdataexpectations.core.TerminalStatus
import io.github.kdataexpectations.core.ValidationException
import io.trino.jdbc.QueryStats
import io.trino.jdbc.TrinoConnection
import io.trino.jdbc.TrinoResultSet
import io.trino.jdbc.TrinoStatement
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLRecoverableException
import java.sql.SQLTimeoutException
import java.sql.SQLTransientConnectionException
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/** Cursor statistics and the independently confirmed terminal status, when available. */
data class TrinoQueryObservation(
    val queryId: String?,
    val serverState: String?,
    val terminalStatus: TerminalStatus,
    val physicalInputBytes: Long?,
    val processedRows: Long?,
)

/** Reads query history with a dedicated unpooled DataSource allowed to see the target query. */
class TrinoQueryStatusObserver(private val dataSource: DataSource) : (String) -> TerminalStatus? {
    override fun invoke(queryId: String): TerminalStatus? = dataSource.connection.use { connection ->
        if (connection !is TrinoConnection || !connection.autoCommit) return@use null
        connection.prepareStatement(
            "SELECT state, error_code FROM system.runtime.queries WHERE query_id = ?"
        ).use { statement ->
            statement.queryTimeout = 1
            statement.setString(1, queryId)
            statement.executeQuery().use { rows ->
                if (rows.next()) serverTerminal(rows.getString(1), rows.getString(2)) else null
            }
        }
    }
}

internal class TrinoExecution(
    private val connection: Connection,
    private val query: CompiledPlan,
    private val observer: ((TrinoQueryObservation) -> Unit)?,
    private val onUnusable: () -> Unit,
    private val terminalObserver: ((String) -> TerminalStatus?)? = null,
    private val scanLimitBytes: Long? = null,
) : ExecutionHandle {
    private val localId = "trino-local-${UUID.randomUUID()}"
    private val queryId = AtomicReference<String?>()
    private val stats = AtomicReference<QueryStats?>()
    private val status = AtomicReference(TerminalStatus.RUNNING)
    private val statement = AtomicReference<PreparedStatement?>()
    private val started = AtomicBoolean()
    private val submitted = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val cancellationRequested = AtomicBoolean()
    private val cancellationSentWithId = AtomicBoolean()

    override val executionId: String get() = queryId.get() ?: localId

    override fun awaitOutcome(budget: RemainingBudget): QueryResult {
        if (closed.get() || !started.compareAndSet(false, true)) {
            throw ValidationException("INVALID_EXECUTION", "Execution handle must be awaited once")
        }
        val startedAt = System.nanoTime()
        fun remainingMillis() = budget.remainingMillis - (System.nanoTime() - startedAt) / 1_000_000
        fun checkpoint() {
            if (cancellationRequested.get()) throw ValidationException("CANCELLED", "Trino execution was cancelled")
            if (remainingMillis() <= 0 || budget.statementTimeoutSeconds <= 0) {
                throw ValidationException("TIMEOUT", "Trino execution deadline exhausted")
            }
            if (scanLimitBytes != null && (stats.get()?.physicalInputBytes ?: 0) > scanLimitBytes) {
                throw ValidationException("SCAN_BUDGET_EXCEEDED", "Trino observed physical input exceeded the scan limit")
            }
        }

        try {
            checkpoint()
            val prepared = connection.prepareStatement(query.sql)
            statement.set(prepared)
            if (closed.get()) {
                if (statement.compareAndSet(prepared, null)) prepared.close()
                throw ValidationException("CANCELLED", "Trino execution was closed before submission")
            }
            prepared.unwrap(TrinoStatement::class.java).setProgressMonitor(::recordStats)
            if (query.shape == ResultShape.METADATA) prepared.maxRows = 1
            bindTrino(prepared, query.bindings)
            checkpoint()
            prepared.queryTimeout = minOf(budget.statementTimeoutSeconds.toLong(), (remainingMillis() + 999) / 1000)
                .coerceAtLeast(1).toInt()
            submitted.set(true)
            if (cancellationRequested.get()) {
                submitted.set(false)
                checkpoint()
            }
            return prepared.executeQuery().use { rows ->
                val cursor = rows.unwrap(TrinoResultSet::class.java)
                recordStats(cursor.stats)
                val result = readTrinoResult(rows, query.shape, ::checkpoint)
                recordStats(cursor.stats)
                checkpoint()
                val terminal = observedTerminal()
                status.set(terminal ?: if (query.shape == ResultShape.ROWS) TerminalStatus.SUCCEEDED else TerminalStatus.UNKNOWN)
                result
            }.also {
                // A metadata-only plan may close a live cursor without draining it.
                if (status.get() == TerminalStatus.UNKNOWN && settleCancellation() == TerminalStatus.UNKNOWN) {
                    throw unconfirmed(ValidationException("QUERY_ERROR", "Trino metadata cursor closed before completion"))
                }
            }
        } catch (error: SQLException) {
            val serverError = error.serverFailure()
            if (serverError != null) {
                status.set(if (serverError.errorCode == USER_CANCELED) TerminalStatus.CANCELLED else TerminalStatus.FAILED)
                throw trinoFailure(serverError)
            }
            val failure = trinoFailure(error)
            val requested = cancellationRequested.get()
            if (failure.code == "CONNECTION_ERROR") onUnusable()
            val terminal = settleCancellation()
            if (terminal == TerminalStatus.UNKNOWN && failure.code != "CONNECTION_ERROR") {
                throw unconfirmed(failure)
            }
            if (requested && failure.code == "QUERY_ERROR" && terminal == TerminalStatus.CANCELLED) {
                throw ValidationException("CANCELLED", "Trino execution was cancelled and termination was confirmed", error)
            }
            throw failure
        } catch (error: ValidationException) {
            if (error.code == "CANCEL_UNCONFIRMED") throw error
            val terminal = settleCancellation()
            if (terminal == TerminalStatus.UNKNOWN) throw unconfirmed(error)
            if (error.code == "CANCELLED" && terminal != TerminalStatus.CANCELLED) {
                throw ValidationException("CANCEL_REQUESTED", "Trino result collection stopped after cancellation was requested. " +
                    "The server reported $terminal", error)
            }
            throw error
        }
    }

    private fun recordStats(update: QueryStats) {
        queryId.compareAndSet(null, update.queryId)
        stats.updateAndGet { previous ->
            if (serverTerminal(previous?.state) != null && serverTerminal(update.state) == null) previous else update
        }
    }

    private fun observedTerminal(): TerminalStatus? = serverTerminal(stats.get()?.state)

    private fun Throwable.serverFailure(): SQLException? = generateSequence(this) { it.cause }.take(8)
        .filterIsInstance<SQLException>().firstOrNull { error ->
            val id = error.message?.let(QUERY_FAILURE::find)?.groupValues?.get(1) ?: return@firstOrNull false
            queryId.compareAndSet(null, id)
            true
        }

    private fun settleCancellation(): TerminalStatus {
        val terminal = if (!submitted.get()) {
            if (cancellationRequested.get()) TerminalStatus.CANCELLED else TerminalStatus.FAILED
        } else {
            val observed = observedTerminal()
            if (observed == null) {
                cancellationRequested.set(true)
                sendCancel()
            }
            if (observed == null || observed == TerminalStatus.FAILED && cancellationRequested.get()) {
                queryId.get()?.let { id -> runCatching { terminalObserver?.invoke(id) }.getOrNull() }
                    ?.takeUnless { it == TerminalStatus.RUNNING } ?: observed ?: TerminalStatus.UNKNOWN
            } else observed
        }
        status.set(terminal)
        if (terminal == TerminalStatus.UNKNOWN) onUnusable()
        return terminal
    }

    private fun sendCancel(): Boolean {
        val prepared = statement.get() ?: return false
        if (queryId.get() != null && !cancellationSentWithId.compareAndSet(false, true)) return true
        return try {
            prepared.cancel()
            true
        } catch (_: SQLException) {
            onUnusable()
            false
        }
    }

    override fun requestCancel(): Boolean {
        if (status.get() != TerminalStatus.RUNNING || observedTerminal() != null) return false
        if (!cancellationRequested.compareAndSet(false, true)) return false
        return !submitted.get() || sendCancel()
    }

    override fun terminalStatus(): TerminalStatus = status.get()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            if (status.get() == TerminalStatus.RUNNING) {
                cancellationRequested.set(true)
                settleCancellation()
            }
            statement.getAndSet(null)?.close()
        } catch (error: SQLException) {
            onUnusable()
            throw ValidationException("RESOURCE_ERROR", "Failed to close Trino statement", error)
        } finally {
            val current = stats.get()
            // Evidence consumers must not interrupt driver progress or run cleanup.
            runCatching {
                observer?.invoke(TrinoQueryObservation(queryId.get(), current?.state, status.get(),
                    current?.physicalInputBytes, current?.processedRows))
            }
        }
    }
}

private fun unconfirmed(cause: ValidationException) = ValidationException(
    "CANCEL_UNCONFIRMED", "${cause.message}. Trino query termination could not be confirmed", cause,
)

private fun serverTerminal(state: String?, errorCode: String? = null): TerminalStatus? = when (state) {
    "FINISHED" -> TerminalStatus.SUCCEEDED
    "FAILED" -> if (errorCode == "USER_CANCELED") TerminalStatus.CANCELLED else TerminalStatus.FAILED
    "CANCELED", "CANCELLED" -> TerminalStatus.CANCELLED
    else -> null
}

private const val USER_CANCELED = 3
private const val EXCEEDED_TIME_LIMIT = 131075
private const val EXCEEDED_SCAN_LIMIT = 131081
private val QUERY_FAILURE = Regex("^Query failed \\(#([a-z0-9_]{1,80})\\):")

internal fun trinoFailure(error: SQLException): ValidationException {
    val state = error.sqlState?.takeIf { it.matches(Regex("[A-Za-z0-9]{5}")) } ?: "unknown"
    val code = when {
        error.errorCode == USER_CANCELED -> "CANCELLED"
        error.errorCode == EXCEEDED_SCAN_LIMIT -> "SCAN_BUDGET_EXCEEDED"
        error.errorCode == EXCEEDED_TIME_LIMIT || error is SQLTimeoutException || state in setOf("HYT00", "HYT01") -> "TIMEOUT"
        state.startsWith("08") || error is SQLNonTransientConnectionException || error is SQLTransientConnectionException ||
            error is SQLRecoverableException || generateSequence<Throwable>(error) { it.cause }.take(8).any { it is IOException } -> "CONNECTION_ERROR"
        else -> "QUERY_ERROR"
    }
    return ValidationException(code, "Trino operation failed (SQLState $state, vendor code ${error.errorCode})", error)
}

internal fun bindTrino(statement: PreparedStatement, values: List<BoundValue>) {
    values.forEachIndexed { index, bound ->
        val position = index + 1
        when (val value = bound.value) {
            is BigDecimal -> statement.setBigDecimal(position, trinoDecimal(value))
            is BigInteger -> statement.setBigDecimal(position, trinoDecimal(value.toBigDecimal()))
            is OffsetDateTime -> statement.setObject(position, value.toInstant())
            null, is String, is Boolean, is Byte, is Short, is Int, is Long, is Float, is Double,
            is Instant, is LocalDate, is LocalDateTime -> statement.setObject(position, value)
            else -> throw ValidationException("UNSUPPORTED_TYPE", "Unsupported Trino JDBC parameter type")
        }
    }
}

private fun trinoDecimal(value: BigDecimal): BigDecimal {
    if (value.precision().toLong() - minOf(value.scale().toLong(), 0L) > 38 || value.scale() > 38) {
        throw ValidationException("UNSUPPORTED_TYPE", "Trino DECIMAL supports at most 38 digits and scale")
    }
    // The driver renders BigDecimal.toString() verbatim in a DECIMAL literal, whose grammar has no exponent.
    return if ('E' in value.toString()) object : BigDecimal(value.toPlainString()) {
        override fun toString(): String = toPlainString()
        override fun toByte(): Byte = toInt().toByte()
        override fun toShort(): Short = toInt().toShort()
    } else value
}

private const val MAX_RESULT_ROWS = 10_000
private const val MAX_RESULT_COLUMNS = 256
private const val MAX_RESULT_CELLS = 100_000
private const val MAX_TEXT_CHARS = 1_000_000
private const val MAX_RESULT_TEXT_CHARS = 8_000_000
private val NATIVE_TIME_PRECISION = Regex("(?:timestamp|time)\\((\\d+)\\)(?: with time zone)?", RegexOption.IGNORE_CASE)

internal fun trinoTemporalPrecision(typeName: String): Int? =
    NATIVE_TIME_PRECISION.matchEntire(typeName)?.groupValues?.get(1)?.toIntOrNull()

private fun readTrinoResult(rows: ResultSet, shape: ResultShape, checkpoint: () -> Unit): QueryResult {
    checkpoint()
    val metadata = rows.metaData
    val width = metadata.columnCount
    if (width > MAX_RESULT_COLUMNS) throw ValidationException("RESULT_LIMIT_EXCEEDED", "Too many Trino result columns")
    val columns = (1..width).map(metadata::getColumnLabel)
    if (columns.any(String::isBlank) || columns.toSet().size != columns.size) {
        throw ValidationException("INVALID_RESULT", "Trino result column labels must be non-empty and unique")
    }
    if (shape == ResultShape.METADATA) {
        // Native metadata plans can return data, so the statement caps this probe at one row.
        rows.next()
        return QueryResult(emptyList(), columns)
    }
    val types = IntArray(width) { index ->
        val position = index + 1
        val type = metadata.getColumnType(position)
        if (type == Types.TIMESTAMP || type == Types.TIMESTAMP_WITH_TIMEZONE || type == Types.TIME) {
            val precision = trinoTemporalPrecision(metadata.getColumnTypeName(position))
            if (precision == null || precision !in 0..6) {
                throw ValidationException("UNSUPPORTED_TYPE", "Trino temporal results require microsecond precision or coarser")
            }
        }
        type
    }

    val data = mutableListOf<Map<String, Any?>>()
    var textChars = 0L
    while (true) {
        checkpoint()
        if (!rows.next()) break
        if (data.size >= MAX_RESULT_ROWS || (data.size + 1L) * width > MAX_RESULT_CELLS) {
            throw ValidationException("RESULT_LIMIT_EXCEEDED", "Too many Trino result rows or cells")
        }
        data.add(columns.mapIndexed { index, name ->
            checkpoint()
            val position = index + 1
            val value = when (types[index]) {
                Types.TIMESTAMP_WITH_TIMEZONE -> rows.getObject(position, Instant::class.java)
                Types.TIMESTAMP -> rows.getObject(position, LocalDateTime::class.java)
                Types.DATE -> rows.getObject(position, LocalDate::class.java)
                Types.TIME -> rows.getString(position)?.let(LocalTime::parse)
                else -> normalizeTrinoValue(rows.getObject(position))
            }
            if (value is String) {
                textChars += value.length
                if (value.length > MAX_TEXT_CHARS || textChars > MAX_RESULT_TEXT_CHARS) {
                    throw ValidationException("RESULT_LIMIT_EXCEEDED", "Trino result text is too large")
                }
            }
            name to value
        }.toMap())
    }
    return QueryResult(data, columns)
}

private fun normalizeTrinoValue(value: Any?): Any? = when (value) {
    null, is Boolean, is String, is Long, is BigDecimal -> value
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is Float -> value.also { if (!it.isFinite()) throw ValidationException("INVALID_RESULT", "Non-finite Trino numeric result") }
    is Double -> value.also { if (!it.isFinite()) throw ValidationException("INVALID_RESULT", "Non-finite Trino numeric result") }
    else -> throw ValidationException("UNSUPPORTED_TYPE", "Unsupported Trino JDBC result type")
}
