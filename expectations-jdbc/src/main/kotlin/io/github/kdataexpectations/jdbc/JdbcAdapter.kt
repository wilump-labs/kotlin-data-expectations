package io.github.kdataexpectations.jdbc

import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.sql.NativeSqlPolicy
import io.github.kdataexpectations.sql.SqlCompiler
import io.github.kdataexpectations.sql.SqlColumnKind
import io.github.kdataexpectations.sql.SqlDialect
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLRecoverableException
import java.sql.SQLTimeoutException
import java.sql.SQLTransientConnectionException
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.IdentityHashMap
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlin.math.ceil

/**
 * JDBC implementation of the execution SPI. An adapter must be given an independent,
 * read-only data source with least-privilege credentials; it never commits a caller's work.
 */
abstract class JdbcAdapter(
    private val dataSource: DataSource,
    private val dialect: SqlDialect,
    final override val descriptor: AdapterDescriptor,
    private val allowNativeSql: Boolean = false,
    private val discardConnection: ((Connection) -> Unit)? = null,
) : DataPlatformAdapter {
    private val compiler = SqlCompiler(dialect)

    final override fun validateConfiguration(suite: SuiteSpec) {
        when (val dataset = suite.dataset) {
            is DatasetRef.Relation -> validateRelation(dataset.relation)
            is DatasetRef.Query -> validateNative(suite, dataset.platform, dataset.sql, dataset.bind.size)
        }
        suite.rules.forEach { validateRule(suite, it) }
    }

    private fun validateRule(suite: SuiteSpec, rule: RuleSpec) {
        if (rule.type == "unexpected_rows") {
            val platform = rule.options["platform"] as? String
                ?: throw ValidationException("INVALID_CONFIGURATION", "Native query platform is required")
            val sql = rule.options["sql"] as? String
                ?: throw ValidationException("INVALID_CONFIGURATION", "Native query SQL is required")
            val bind = rule.options["bind"]
            val count = when (bind) {
                null -> 0
                is List<*> -> {
                    if (bind.any { it !is String }) throw ValidationException("INVALID_CONFIGURATION", "Native query bind names must be strings")
                    bind.size
                }
                else -> throw ValidationException("INVALID_CONFIGURATION", "Native query bind names must be a list")
            }
            validateNative(suite, platform, sql, count)
        }
    }

    private fun validateNative(suite: SuiteSpec, platform: String, sql: String, parameterCount: Int) {
        if (platform != descriptor.platform) {
            throw ValidationException("PLATFORM_MISMATCH", "Native query does not target the registered platform")
        }
        if (!allowNativeSql) {
            throw ValidationException("NATIVE_SQL_DISABLED", "Native SQL is not enabled for this source")
        }
        if (suite.consistency != ConsistencyMode.STATEMENT) {
            throw ValidationException("UNSUPPORTED_CONSISTENCY", "Native SQL requires statement consistency")
        }
        if (NativeSqlPolicy.parameterCount(sql) != parameterCount) {
            throw ValidationException("INVALID_CONFIGURATION", "Native SQL parameter count does not match bind names")
        }
    }

    protected open fun validateRelation(relation: RelationRef) {
        if (relation.catalog != null) {
            throw ValidationException("INVALID_IDENTIFIER", "This platform uses schema.table relation names")
        }
        dialect.relation(relation)
    }

    final override fun open(request: ExecutionRequest): RunContext {
        validateConfiguration(request.suite)
        // A generic DataSource cannot guarantee connection acquisition, network reads,
        // server cancellation and pool disposal within a caller-selected hard deadline.
        if (request.budget.required) {
            throw ValidationException("UNSUPPORTED_CAPABILITY", "Required deadline is not supported by this JDBC source")
        }
        val started = System.nanoTime()
        remainingStatementTimeout(request, started)
        val connection = try {
            dataSource.connection
        } catch (exception: SQLException) {
            throw sqlFailure("CONNECTION_ERROR", exception)
        }
        var original: ConnectionState? = null
        var resetSession: (() -> Unit)? = null
        try {
            remainingStatementTimeout(request, started)
            original = ConnectionState(connection.autoCommit, connection.isReadOnly, connection.transactionIsolation)
            if (!original.autoCommit) {
                // Closing a transaction-aware proxy may release a caller-owned connection,
                // but rollback/commit/autoCommit changes must never be made on that connection.
                throw ValidationException("UNSUPPORTED_CAPABILITY", "Validation requires a connection with no active transaction")
            }
            resetSession = configureSession(connection, request) { remainingStatementTimeout(request, started) }
            val probeTimeout = remainingStatementTimeout(request, started)
            var guard: () -> Unit = {}
            val relation = if (request.suite.consistency == ConsistencyMode.SNAPSHOT) {
                val relation = (request.suite.dataset as? DatasetRef.Relation)?.relation
                    ?: throw ValidationException("UNSUPPORTED_CONSISTENCY", "Snapshot requires a direct base table")
                guard = snapshotGuard(connection, relation)
                verifySnapshotRelation(connection, relation, probeTimeout)
                relation
            } else {
                null
            }
            // A no-row metadata probe also opens the relation before the engine's
            // transactional metadata recheck. Raw SQL has already passed the source gate.
            val columnTypes = describe(connection, request, dialect, remainingStatementTimeout(request, started))
            if (relation != null) {
                verifySnapshotRelation(connection, relation, remainingStatementTimeout(request, started))
            }
            guard()
            remainingStatementTimeout(request, started)
            val platformVersion = connection.metaData.databaseProductVersion
            remainingStatementTimeout(request, started)
            val evidence = ConsistencyEvidence(request.suite.consistency, consistencyDetails(request.suite.consistency))
            return JdbcRunContext(
                connection, original, resetSession, evidence, compiler, columnTypes,
                descriptor.platform, platformVersion,
                discardConnection, guard,
                validateOperation = { operation ->
                    if (operation.request != request) {
                        throw ValidationException("INVALID_PLAN", "Operation belongs to a different validation request")
                    }
                    validateRule(request.suite, operation.rule)
                    operation.native?.let { native ->
                        if (native.effectiveTarget.isBlank() ||
                            (native.boundValues != null && native.bind.isNotEmpty()) ||
                            native.bind.any { it !in request.parameters }
                        ) {
                            throw ValidationException("INVALID_PLAN", "Native plan target and parameter binding must be valid")
                        }
                        validateNative(request.suite, native.platform, native.sql, native.boundValues?.size ?: native.bind.size)
                    }
                },
                nativeAllowed = allowNativeSql && request.suite.consistency == ConsistencyMode.STATEMENT,
            )
        } catch (exception: Throwable) {
            val cleanup = runCatching {
                if (original?.autoCommit == false) {
                    // Caller-owned transaction; no session mutation took place.
                    connection.close()
                } else if (resetSession != null && original != null) {
                    val damaged = exception is SQLException &&
                        (isConnectionFailure(exception) || isTimeout(exception))
                    releaseConnection(connection, original, resetSession, damaged, discardConnection)
                } else {
                    discard(connection, discardConnection)
                }
            }.exceptionOrNull()
            if (cleanup != null) {
                if (exception is Exception) {
                    throw ValidationException("RESOURCE_ERROR", "Failed to dispose validation connection after setup failure", cleanup)
                        .also { it.addSuppressed(exception) }
                }
                exception.addSuppressed(cleanup)
            }
            if (exception is SQLException) throw queryFailure(exception)
            throw exception
        }
    }

    /**
     * Establishes a read-only validation transaction and returns a session restoration
     * callback. Failure during setup causes the connection to be discarded.
     */
    protected abstract fun configureSession(
        connection: Connection,
        request: ExecutionRequest,
        remainingTimeout: () -> Int,
    ): () -> Unit

    protected abstract fun verifySnapshotRelation(connection: Connection, relation: RelationRef, timeout: Int)

    /** Backend-specific check for metadata changes that would invalidate the snapshot. */
    protected open fun snapshotGuard(connection: Connection, relation: RelationRef): () -> Unit = {}
    protected abstract fun consistencyDetails(mode: ConsistencyMode): String
}

private data class ConnectionState(val autoCommit: Boolean, val readOnly: Boolean, val isolation: Int)

private fun describe(
    connection: Connection,
    request: ExecutionRequest,
    dialect: SqlDialect,
    timeout: Int,
): Map<String, SqlColumnKind> {
    val dataset = request.suite.dataset
    val (source, bindings) = when (dataset) {
        is DatasetRef.Relation -> dialect.relation(dataset.relation) to emptyList()
        is DatasetRef.Query -> "(${dataset.sql})" to dataset.bind.map { name ->
            request.parameters[name]
                ?: throw ValidationException("INVALID_PARAMETERS", "Native query bind parameter is missing")
        }
    }
    return connection.prepareStatement("SELECT * FROM $source AS dq_metadata WHERE 1 = 0").use { statement ->
        statement.queryTimeout = timeout
        bindings.forEachIndexed { index, value -> bind(statement, index + 1, value) }
        statement.executeQuery().use { rows ->
            val metadata = rows.metaData
            val names = columnLabels(metadata)
            names.mapIndexed { index, name -> name to columnKind(metadata, index + 1, dialect.id) }.toMap()
        }
    }
}

private fun columnKind(metadata: ResultSetMetaData, index: Int, platform: String): SqlColumnKind = when (metadata.getColumnType(index)) {
    Types.VARCHAR, Types.NVARCHAR, Types.LONGVARCHAR, Types.LONGNVARCHAR -> SqlColumnKind.TEXT
    // Fixed-width CHAR storage may strip/pad trailing characters before a comparison.
    Types.CHAR, Types.NCHAR -> SqlColumnKind.OTHER
    Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> SqlColumnKind.EXACT_NUMBER
    Types.NUMERIC, Types.DECIMAL -> {
        if (metadata.getScale(index) in 0..9 && metadata.getPrecision(index) - metadata.getScale(index) <= 29 &&
            metadata.getPrecision(index) <= 38
        ) SqlColumnKind.EXACT_NUMBER else SqlColumnKind.OTHER
    }
    Types.REAL, Types.FLOAT, Types.DOUBLE -> SqlColumnKind.APPROX_NUMBER
    Types.DATE -> SqlColumnKind.DATE
    Types.TIMESTAMP_WITH_TIMEZONE -> if (metadata.getScale(index) <= 6) SqlColumnKind.TIMESTAMP else SqlColumnKind.OTHER
    Types.TIMESTAMP -> {
        if (metadata.getScale(index) > 6) SqlColumnKind.OTHER
        else if (platform == "h2" || metadata.getColumnTypeName(index).equals("DATETIME", ignoreCase = true)) {
            SqlColumnKind.LOCAL_DATE_TIME
        } else SqlColumnKind.TIMESTAMP
    }
    Types.BOOLEAN -> SqlColumnKind.BOOLEAN
    Types.BIT -> if (metadata.getPrecision(index) == 1) SqlColumnKind.BOOLEAN else SqlColumnKind.OTHER
    else -> SqlColumnKind.OTHER
}

private fun remainingStatementTimeout(request: ExecutionRequest, started: Long): Int {
    val elapsed = (System.nanoTime() - started) / 1_000_000
    val remaining = request.budget.timeout.toMillis() - elapsed
    if (remaining <= 0) throw ValidationException("TIMEOUT", "Validation deadline exhausted")
    return minOf(
        ceil(remaining / 1000.0).toLong().coerceAtLeast(1),
        ceil(request.budget.statementTimeout.toMillis() / 1000.0).toLong().coerceAtLeast(1),
        Int.MAX_VALUE.toLong(),
    ).toInt()
}

/**
 * An eviction callback must remove the physical connection from the pool, not
 * return it as a normal reusable connection. If eviction cannot be confirmed,
 * leave the handle checked out and surface the failure for host intervention.
 */
internal fun discard(connection: Connection, customDisposer: ((Connection) -> Unit)?) {
    if (customDisposer != null) {
        try {
            customDisposer(connection)
            return
        } catch (exception: Exception) {
            throw ValidationException("RESOURCE_ERROR",
                "Host connection disposal failed; connection was not returned to the pool", exception)
        }
    }

    try {
        if (!connection.isClosed) connection.abort { command -> command.run() }
        if (!connection.isClosed) {
            throw ValidationException("RESOURCE_ERROR",
                "Physical JDBC abort is unconfirmed; supply a host eviction callback")
        }
    } catch (exception: ValidationException) {
        throw exception
    } catch (exception: Exception) {
        throw ValidationException("RESOURCE_ERROR",
            "Damaged connection abort failed; connection was not returned to the pool", exception)
    }

    try {
        connection.close()
    } catch (exception: Exception) {
        throw ValidationException("RESOURCE_ERROR", "Failed to release aborted connection handle", exception)
    }
}

private fun releaseConnection(
    connection: Connection,
    original: ConnectionState,
    resetSession: () -> Unit,
    damaged: Boolean,
    customDisposer: ((Connection) -> Unit)?,
) {
    if (damaged) {
        discard(connection, customDisposer)
        return
    }
    val restored = runCatching {
        connection.rollback()
        connection.autoCommit = true
        resetSession()
        connection.transactionIsolation = original.isolation
        connection.isReadOnly = original.readOnly
        connection.autoCommit = original.autoCommit
    }
    if (restored.isSuccess) {
        try {
            connection.close()
        } catch (exception: SQLException) {
            discard(connection, customDisposer)
            throw sqlFailure("RESOURCE_ERROR", exception)
        }
    } else {
        discard(connection, customDisposer)
        throw ValidationException("RESOURCE_ERROR", "Failed to restore validation connection")
    }
}

private class JdbcRunContext(
    private val connection: Connection,
    private val original: ConnectionState,
    private val resetSession: () -> Unit,
    override val consistency: ConsistencyEvidence,
    private val compiler: SqlCompiler,
    private val columnTypes: Map<String, SqlColumnKind>,
    private val platform: String,
    override val platformVersion: String?,
    private val discardConnection: ((Connection) -> Unit)?,
    private val verifyConsistency: () -> Unit,
    private val validateOperation: (PlanOperation) -> Unit,
    private val nativeAllowed: Boolean,
) : SnapshotBatchRunContext {
    override val budgetEvidence: String =
        "Cooperative JDBC statement timeout; acquisition/network/terminal guarantees depend on host driver and pool. " +
            "Unconfirmed cancellation requires connection disposal."
    private val issued = IdentityHashMap<CompiledPlan, Boolean>()
    private val active = mutableSetOf<JdbcHandle>()
    private val closed = AtomicBoolean(false)
    private val damaged = AtomicBoolean(false)

    override fun compile(operation: PlanOperation): CompiledPlan {
        ensureUsable()
        validateOperation(operation)
        val query = compiler.compile(operation, columnTypes)
        if (query.nativeSql && !nativeAllowed) {
            throw ValidationException("NATIVE_SQL_DISABLED", "Native SQL is not enabled in this validation context")
        }
        synchronized(issued) { issued[query] = true }
        return query
    }

    override fun compileBatch(operations: List<PlanOperation>): CompiledBatch? {
        if (platform != "h2" && platform != "mysql") return null
        ensureUsable()
        operations.forEach(validateOperation)
        val batch = compiler.compileBatch(operations, columnTypes) ?: return null
        synchronized(issued) { issued[batch.query] = true }
        return batch
    }

    override fun start(query: CompiledPlan, budget: RemainingBudget): ExecutionHandle {
        ensureUsable()
        if (budget.remainingMillis <= 0 || budget.statementTimeoutSeconds <= 0) {
            throw ValidationException("TIMEOUT", "Validation deadline exhausted")
        }
        if (synchronized(issued) { issued.remove(query) } != true) {
            throw ValidationException("INVALID_PLAN", "Only plans compiled by this validation context may execute")
        }
        // JDBC connections are not a concurrent execution abstraction. The validator
        // creates one execution handle at a time per run.
        if (synchronized(active) { active.isNotEmpty() }) {
            throw ValidationException("UNSUPPORTED_CAPABILITY", "Concurrent operations within one JDBC run are unsupported")
        }
        var statement: PreparedStatement? = null
        try {
            statement = connection.prepareStatement(query.sql)
            statement.queryTimeout = effectiveTimeout(budget)
            statement.maxRows = MAX_RESULT_ROWS + 1
            query.bindings.forEachIndexed { index, value -> bind(statement, index + 1, value) }
            val handle = JdbcHandle(
                statement, query.shape, platform, verifyConsistency,
                onDamaged = { damaged.set(true) },
                onClosed = { synchronized(active) { active.remove(it) } },
            )
            synchronized(active) { active.add(handle) }
            return handle
        } catch (exception: SQLException) {
            if (isTimeout(exception) || isConnectionFailure(exception)) damaged.set(true)
            if (isTimeout(exception)) runCatching { statement?.cancel() }
            closeFailedStatement(statement)
            throw queryFailure(exception)
        } catch (exception: Throwable) {
            closeFailedStatement(statement)
            throw exception
        }
    }

    private fun closeFailedStatement(statement: PreparedStatement?) {
        try {
            statement?.close()
        } catch (_: SQLException) {
            damaged.set(true)
        }
    }

    private fun ensureUsable() {
        if (closed.get() || damaged.get()) {
            throw ValidationException("CONNECTION_ERROR", "Validation context is no longer usable")
        }
        verifyRunConsistency()
    }

    private fun verifyRunConsistency() {
        try {
            verifyConsistency()
        } catch (exception: SQLException) {
            if (isTimeout(exception) || isConnectionFailure(exception)) damaged.set(true)
            throw queryFailure(exception)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val handles = synchronized(active) { active.toList() }
        for (handle in handles) {
            runCatching { handle.close() }.onFailure { damaged.set(true) }
        }
        synchronized(issued) { issued.clear() }
        val drift = if (damaged.get()) null else runCatching(::verifyRunConsistency).exceptionOrNull()
        try {
            releaseConnection(connection, original, resetSession, damaged.get(), discardConnection)
        } catch (cleanup: Throwable) {
            if (drift != null) cleanup.addSuppressed(drift)
            throw cleanup
        }
        if (drift != null) throw drift
    }
}

private class JdbcHandle(
    private val statement: PreparedStatement,
    private val shape: ResultShape,
    private val platform: String,
    private val verifyConsistency: () -> Unit,
    private val onDamaged: () -> Unit,
    private val onClosed: (JdbcHandle) -> Unit,
) : ExecutionHandle {
    override val executionId: String = UUID.randomUUID().toString()
    private val state = AtomicReference(TerminalStatus.RUNNING)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    override fun awaitOutcome(budget: RemainingBudget): QueryResult {
        if (closed.get() || !started.compareAndSet(false, true)) {
            throw ValidationException("INVALID_EXECUTION", "Execution handle must be awaited once")
        }
        if (cancelRequested.get()) {
            state.set(TerminalStatus.CANCELLED)
            throw ValidationException("CANCELLED", "Validation execution was cancelled")
        }
        if (budget.remainingMillis <= 0 || budget.statementTimeoutSeconds <= 0) {
            state.set(TerminalStatus.FAILED)
            throw ValidationException("TIMEOUT", "Validation deadline exhausted")
        }
        val startedAt = System.nanoTime()
        fun millisLeft() = budget.remainingMillis - (System.nanoTime() - startedAt) / 1_000_000
        fun checkBeforeExecution() {
            if (cancelRequested.get()) {
                state.set(TerminalStatus.CANCELLED)
                throw ValidationException("CANCELLED", "Validation execution was cancelled")
            }
            if (millisLeft() <= 0) {
                state.set(TerminalStatus.FAILED)
                throw ValidationException("TIMEOUT", "Validation deadline exhausted before query execution")
            }
        }
        try {
            verifyConsistency()
            checkBeforeExecution()
            statement.queryTimeout = effectiveTimeout(budget.copy(remainingMillis = millisLeft()))
            checkBeforeExecution()
            val outcome = statement.executeQuery().use { result ->
                readResult(result, shape, platform) {
                    if (cancelRequested.get() || millisLeft() <= 0) {
                        requestCancel()
                        onDamaged()
                        state.set(TerminalStatus.UNKNOWN)
                        throw ValidationException("CANCEL_UNCONFIRMED", "Execution cancelled or deadline exhausted; terminal state unconfirmed")
                    }
                }
            }
            if (millisLeft() > 0) verifyConsistency()
            state.set(TerminalStatus.SUCCEEDED)
            if (millisLeft() <= 0) {
                throw ValidationException("TIMEOUT", "Validation deadline exhausted after query completion")
            }
            return outcome
        } catch (exception: SQLException) {
            val timedOut = isTimeout(exception)
            if (timedOut || cancelRequested.get() || isConnectionFailure(exception)) {
                // A JDBC timeout/cancel exception is not portable proof of terminal server execution.
                state.set(TerminalStatus.UNKNOWN)
                onDamaged()
            } else {
                state.set(TerminalStatus.FAILED)
            }
            throw queryFailure(exception, cancelRequested.get())
        } catch (exception: Throwable) {
            state.compareAndSet(TerminalStatus.RUNNING, TerminalStatus.FAILED)
            throw exception
        }
    }

    override fun requestCancel(): Boolean {
        if (state.get() !in setOf(TerminalStatus.RUNNING, TerminalStatus.UNKNOWN)) return false
        if (!cancelRequested.compareAndSet(false, true)) return false
        return try {
            statement.cancel()
            true
        } catch (_: SQLException) {
            state.set(TerminalStatus.UNKNOWN)
            onDamaged()
            false
        }
    }

    override fun terminalStatus(): TerminalStatus = state.get()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            if (state.get() == TerminalStatus.RUNNING) {
                requestCancel()
                if (started.get()) {
                    state.set(TerminalStatus.UNKNOWN)
                    onDamaged()
                } else {
                    state.set(TerminalStatus.CANCELLED)
                }
            }
            statement.close()
        } catch (exception: SQLException) {
            onDamaged()
            throw sqlFailure("RESOURCE_ERROR", exception)
        } finally {
            onClosed(this)
        }
    }
}

private const val MAX_RESULT_ROWS = 10_000
private const val MAX_RESULT_COLUMNS = 256
private const val MAX_TEXT_CHARS = 1_000_000
private const val MAX_RESULT_CELLS = 100_000
private const val MAX_RESULT_TEXT_CHARS = 8_000_000

private fun effectiveTimeout(budget: RemainingBudget): Int =
    minOf(budget.statementTimeoutSeconds, ceil(budget.remainingMillis / 1000.0).toLong().coerceAtLeast(1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())

private fun utcCalendar(): Calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))

private fun bind(statement: PreparedStatement, index: Int, bound: BoundValue) {
    when (val value = bound.value) {
        null -> statement.setObject(index, null)
        is String -> statement.setString(index, value)
        is Boolean -> statement.setBoolean(index, value)
        is Byte -> statement.setByte(index, value)
        is Short -> statement.setShort(index, value)
        is Int -> statement.setInt(index, value)
        is Long -> statement.setLong(index, value)
        is BigInteger -> statement.setBigDecimal(index, value.toBigDecimal())
        is BigDecimal -> statement.setBigDecimal(index, value)
        is Float -> statement.setFloat(index, value)
        is Double -> statement.setDouble(index, value)
        is Instant -> statement.setTimestamp(index, Timestamp.from(value), utcCalendar())
        is LocalDate -> statement.setObject(index, value)
        is LocalDateTime -> statement.setObject(index, value)
        is OffsetDateTime -> statement.setTimestamp(index, Timestamp.from(value.toInstant()), utcCalendar())
        else -> throw ValidationException("UNSUPPORTED_TYPE", "Unsupported JDBC parameter type")
    }
}

private fun readResult(result: ResultSet, shape: ResultShape, platform: String, checkpoint: () -> Unit): QueryResult {
    checkpoint()
    val metadata = result.metaData
    val columns = columnLabels(metadata)
    if (shape == ResultShape.METADATA) {
        checkpoint()
        return QueryResult(emptyList(), columns)
    }
    val rows = mutableListOf<Map<String, Any?>>()
    var textChars = 0L
    while (true) {
        checkpoint()
        if (!result.next()) break
        checkpoint()
        if (rows.size >= MAX_RESULT_ROWS || (rows.size + 1L) * columns.size > MAX_RESULT_CELLS) {
            throw ValidationException("RESULT_LIMIT_EXCEEDED", "Query result contains too many rows or cells")
        }
        rows.add(columns.mapIndexed { index, column ->
            checkpoint()
            val value = decode(result, metadata, index + 1, platform)
            if (value is String) {
                textChars += value.length
                if (textChars > MAX_RESULT_TEXT_CHARS) {
                    throw ValidationException("RESULT_LIMIT_EXCEEDED", "Query result total text is too large")
                }
            }
            column to value
        }.toMap())
    }
    return QueryResult(rows, columns)
}

private fun columnLabels(metadata: ResultSetMetaData): List<String> {
    if (metadata.columnCount > MAX_RESULT_COLUMNS) {
        throw ValidationException("RESULT_LIMIT_EXCEEDED", "Query result contains too many columns")
    }
    val columns = (1..metadata.columnCount).map(metadata::getColumnLabel)
    if (columns.any(String::isBlank) || columns.toSet().size != columns.size) {
        throw ValidationException("INVALID_RESULT", "Query result column labels must be non-empty and unique")
    }
    return columns
}

private fun decode(result: ResultSet, metadata: ResultSetMetaData, index: Int, platform: String): Any? {
    val nativeName = metadata.getColumnTypeName(index).uppercase(java.util.Locale.ROOT)
    return when (metadata.getColumnType(index)) {
        Types.TIMESTAMP_WITH_TIMEZONE -> result.getObject(index, OffsetDateTime::class.java)?.toInstant()
        Types.TIMESTAMP -> {
            if (platform == "h2" || nativeName == "DATETIME" || nativeName.contains(" WITHOUT TIME ZONE")) {
                result.getObject(index, LocalDateTime::class.java)
            } else {
                result.getTimestamp(index, utcCalendar())?.toInstant()
            }
        }
        Types.DATE -> result.getObject(index, LocalDate::class.java)
        Types.TIME -> result.getObject(index, LocalTime::class.java)
        else -> normalize(result.getObject(index))
    }
}

private fun normalize(value: Any?): Any? = when (value) {
    null, is Boolean, is Long, is BigDecimal, is Instant, is LocalDate, is LocalDateTime, is LocalTime -> value
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is BigInteger -> value.toBigDecimal()
    is Float -> value.also { if (!it.isFinite()) throw ValidationException("INVALID_RESULT", "Non-finite numeric result") }
    is Double -> value.also { if (!it.isFinite()) throw ValidationException("INVALID_RESULT", "Non-finite numeric result") }
    is String -> value.also {
        if (it.length > MAX_TEXT_CHARS) throw ValidationException("RESULT_LIMIT_EXCEEDED", "Query result text is too large")
    }
    is OffsetDateTime -> value.toInstant()
    else -> throw ValidationException("UNSUPPORTED_TYPE", "Unsupported JDBC result type")
}

private fun isConnectionFailure(exception: SQLException): Boolean =
    exception.sqlState?.startsWith("08") == true || exception is SQLNonTransientConnectionException ||
        exception is SQLTransientConnectionException || exception is SQLRecoverableException

private fun isTimeout(exception: SQLException): Boolean =
    exception is SQLTimeoutException || exception.sqlState in setOf("HYT00", "HYT01", "57014", "70100") ||
        exception.errorCode in setOf(1317, 3024, 57014)

private fun queryFailure(exception: SQLException, cancelRequested: Boolean = false): ValidationException =
    sqlFailure(when {
        cancelRequested || isTimeout(exception) -> "CANCEL_UNCONFIRMED"
        isConnectionFailure(exception) -> "CONNECTION_ERROR"
        else -> "QUERY_ERROR"
    }, exception)

private fun sqlFailure(code: String, exception: SQLException): ValidationException {
    val state = exception.sqlState?.takeIf { it.matches(Regex("[A-Za-z0-9]{5}")) } ?: "unknown"
    return ValidationException(code, "JDBC operation failed (SQLState $state, vendor code ${exception.errorCode})", exception)
}
