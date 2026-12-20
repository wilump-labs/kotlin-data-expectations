package io.github.kdataexpectations.trino

import io.github.kdataexpectations.core.AdapterDescriptor
import io.github.kdataexpectations.core.BoundValue
import io.github.kdataexpectations.core.CompiledPlan
import io.github.kdataexpectations.core.ConsistencyEvidence
import io.github.kdataexpectations.core.ConsistencyMode
import io.github.kdataexpectations.core.DataPlatformAdapter
import io.github.kdataexpectations.core.DatasetRef
import io.github.kdataexpectations.core.ExecutionHandle
import io.github.kdataexpectations.core.ExecutionRequest
import io.github.kdataexpectations.core.PlanOperation
import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.RemainingBudget
import io.github.kdataexpectations.core.RunContext
import io.github.kdataexpectations.core.RuleSpec
import io.github.kdataexpectations.core.SuiteSpec
import io.github.kdataexpectations.core.TerminalStatus
import io.github.kdataexpectations.core.ValidationException
import io.github.kdataexpectations.sql.NativeSqlPolicy
import io.github.kdataexpectations.sql.SqlColumnKind
import io.github.kdataexpectations.sql.SqlCompiler
import io.trino.jdbc.TrinoConnection
import java.math.BigDecimal
import java.sql.Connection
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Types
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * A dedicated SELECT-only Trino DataSource supplies one independent connection per validation.
 * [maxScanBytes], when specified, requires a coordinator session policy no greater than that
 * threshold. Trino terminates a query after observing a breach, so this is a cooperative limit.
 * An optional [terminalObserver] can confirm the server-side termination of cancelled queries.
 * For a pool, [discardConnection] must physically evict damaged leases before returning.
 */
class TrinoAdapter(
    private val dataSource: DataSource,
    private val allowNativeSql: Boolean = false,
    private val maxScanBytes: Long? = null,
    private val queryObserver: ((TrinoQueryObservation) -> Unit)? = null,
    private val terminalObserver: ((String) -> TerminalStatus?)? = null,
    private val discardConnection: ((Connection) -> Unit)? = null,
) : DataPlatformAdapter {
    override val descriptor = AdapterDescriptor("trino", "477")
    private val dialect = TrinoDialect()

    init {
        require(maxScanBytes == null || maxScanBytes > 0) { "Scan threshold must be positive" }
    }

    override fun validateConfiguration(suite: SuiteSpec) {
        when (val dataset = suite.dataset) {
            is DatasetRef.Relation -> dialect.relation(dataset.relation)
            is DatasetRef.Query -> {
                if (dataset.bind.any { it !in suite.parameters }) {
                    throw ValidationException("INVALID_CONFIGURATION", "Query bind refers to an undeclared parameter")
                }
                validateNative(suite, dataset.platform, dataset.sql, dataset.bind.size)
            }
        }
        suite.rules.forEach { validateRule(suite, it) }
    }

    override fun open(request: ExecutionRequest): RunContext {
        validateConfiguration(request.suite)
        if (request.budget.required) {
            throw ValidationException("UNSUPPORTED_CAPABILITY", "A generic Trino DataSource cannot guarantee a hard deadline")
        }
        val started = System.nanoTime()
        fun timeout(): Int {
            val remaining = request.budget.timeout.toNanos() - (System.nanoTime() - started)
            if (remaining <= 0) throw ValidationException("TIMEOUT", "Trino validation deadline exhausted during setup")
            val statementNanos = minOf(remaining, request.budget.statementTimeout.toNanos())
            return ((statementNanos - 1) / 1_000_000_000 + 1).toInt()
        }

        timeout()
        val connection = try {
            dataSource.connection
        } catch (error: SQLException) {
            throw ValidationException("CONNECTION_ERROR", "Could not acquire an independent Trino connection", error)
        }
        var driver = connection as? TrinoConnection
        var restore: (() -> Unit)? = null
        try {
            timeout()
            if (!connection.autoCommit) {
                throw ValidationException("UNSUPPORTED_CAPABILITY", "Trino validation requires a connection with no active transaction")
            }
            val trino = try {
                connection.unwrap(TrinoConnection::class.java)
            } catch (error: SQLException) {
                val failure = trinoFailure(error)
                if (failure.code == "CONNECTION_ERROR" || failure.code == "CANCEL_UNCONFIRMED") throw failure
                throw ValidationException("UNSUPPORTED_CAPABILITY", "Trino validation requires the Trino JDBC driver", error)
            }
            driver = trino
            val timezone = trino.timeZoneId
            val readOnly = connection.isReadOnly
            restore = {
                trino.setTimeZoneId(timezone)
                connection.isReadOnly = readOnly
            }
            trino.setTimeZoneId("UTC")
            connection.isReadOnly = true

            val metadata = TrinoMetadata(connection, ::timeout)
            val scanThreshold = maxScanBytes?.let(metadata::verifyScanThreshold)
            val snapshot = if (request.suite.consistency == ConsistencyMode.SNAPSHOT) {
                val dataset = request.suite.dataset as? DatasetRef.Relation
                    ?: throw ValidationException("UNSUPPORTED_CONSISTENCY", "An Iceberg snapshot requires a direct table")
                metadata.currentSnapshot(dataset.relation)
            } else null
            val queryDialect = TrinoDialect(snapshot)
            val columns = metadata.describe(request, queryDialect)
            val version = connection.metaData.databaseProductVersion
            timeout()
            val consistency = ConsistencyEvidence(request.suite.consistency, if (snapshot == null) {
                "Trino statement-local reads in UTC"
            } else {
                "Iceberg main snapshot $snapshot pinned for the selected relation"
            })
            val budgetEvidence = buildString {
                append("Cooperative Trino query timeout in UTC; hard deadlines are unsupported.")
                if (scanThreshold != null) append(" Coordinator physical-scan termination threshold: $scanThreshold bytes.")
                if (terminalObserver == null) append(" A server-side cancellation observer was not configured.")
            }
            return TrinoRunContext(connection, SqlCompiler(queryDialect), columns, version, consistency,
                budgetEvidence, queryObserver, terminalObserver, scanThreshold,
                validateOperation = { validateOperation(request, it) },
                probeExactDecimalFactors = metadata::hasExactDecimalFactors,
                release = { damaged -> release(connection, trino, restore, damaged) })
        } catch (cause: Throwable) {
            val error = if (cause is SQLException) trinoFailure(cause) else cause
            val code = (error as? ValidationException)?.code
            val damaged = code in setOf("CONNECTION_ERROR", "CANCEL_UNCONFIRMED") ||
                restore != null && (cause.suppressed.isNotEmpty() || code == "TIMEOUT")
            try {
                release(connection, driver, restore, damaged)
            } catch (cleanup: Exception) {
                if (error !is Exception || error is java.util.concurrent.CancellationException || error is InterruptedException) {
                    error.addSuppressed(cleanup)
                    throw error
                }
                cleanup.addSuppressed(error)
                throw cleanup
            }
            throw error
        }
    }

    private fun validateOperation(request: ExecutionRequest, operation: PlanOperation) {
        if (request != operation.request) {
            throw ValidationException("INVALID_PLAN", "Plan belongs to another validation request")
        }
        validateRule(request.suite, operation.rule)
        operation.native?.let { native ->
            if (native.bind.any { it !in request.parameters }) {
                throw ValidationException("INVALID_PLAN", "Native plan is missing a named input")
            }
            validateNative(request.suite, native.platform, native.sql, native.boundValues?.size ?: native.bind.size)
        }
    }

    private fun validateRule(suite: SuiteSpec, rule: RuleSpec) {
        if (rule.type != "unexpected_rows") return
        val platform = rule.options["platform"] as? String
            ?: throw ValidationException("INVALID_CONFIGURATION", "Native rule requires a platform")
        val sql = rule.options["sql"] as? String
            ?: throw ValidationException("INVALID_CONFIGURATION", "Native rule requires SQL")
        val bind = rule.options["bind"] ?: emptyList<String>()
        if (bind !is List<*> || bind.any { it !is String || it !in suite.parameters }) {
            throw ValidationException("INVALID_CONFIGURATION", "Native rule bind names must reference declared parameters")
        }
        validateNative(suite, platform, sql, bind.size)
    }

    private fun validateNative(suite: SuiteSpec, platform: String, sql: String, parameterCount: Int) {
        if (platform != descriptor.platform) throw ValidationException("PLATFORM_MISMATCH", "Native query must target Trino")
        if (!allowNativeSql) throw ValidationException("NATIVE_SQL_DISABLED", "Native SQL is not enabled for this source")
        if (suite.consistency != ConsistencyMode.STATEMENT) {
            throw ValidationException("UNSUPPORTED_CONSISTENCY", "Native SQL requires statement consistency")
        }
        if (NativeSqlPolicy.parameterCount(sql) != parameterCount) {
            throw ValidationException("INVALID_SQL_BIND", "Native SQL parameter count does not match bind names")
        }
    }

    private fun release(connection: Connection, driver: TrinoConnection?, restore: (() -> Unit)?, damaged: Boolean) {
        if (damaged) {
            discard(connection, driver)
            return
        }
        try {
            restore?.invoke()
            connection.close()
        } catch (error: Exception) {
            val failure = ValidationException("RESOURCE_ERROR", "Could not restore or release the Trino connection", error)
            runCatching { discard(connection, driver) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun discard(connection: Connection, driver: TrinoConnection?) {
        try {
            when {
                discardConnection != null -> discardConnection.invoke(connection)
                driver != null && connection === driver -> {
                    driver.close()
                    if (!driver.isClosed) throw ValidationException("RESOURCE_ERROR", "Trino driver close was unconfirmed")
                }
                else -> throw ValidationException("RESOURCE_ERROR", "Provide physical eviction for damaged pooled Trino leases")
            }
        } catch (error: Exception) {
            if (error is ValidationException) throw error
            throw ValidationException("RESOURCE_ERROR", "Damaged Trino connection disposal failed", error)
        }
    }
}

private class TrinoRunContext(
    private val connection: Connection,
    private val compiler: SqlCompiler,
    private val columns: TrinoColumns,
    override val platformVersion: String?,
    override val consistency: ConsistencyEvidence,
    override val budgetEvidence: String,
    private val observer: ((TrinoQueryObservation) -> Unit)?,
    private val terminalObserver: ((String) -> TerminalStatus?)?,
    private val scanThreshold: Long?,
    private val validateOperation: (PlanOperation) -> Unit,
    probeExactDecimalFactors: () -> Boolean,
    private val release: (Boolean) -> Unit,
) : RunContext {
    private val issued = IdentityHashMap<CompiledPlan, Boolean>()
    private val exactDecimalFactors = lazy(probeExactDecimalFactors)
    private var active: ExecutionHandle? = null
    private var closed = false
    private val damaged = AtomicBoolean(false)

    @Synchronized
    override fun compile(operation: PlanOperation): CompiledPlan {
        ensureUsable()
        validateOperation(operation)
        if (operation.native == null && requiresExactDecimalFactors(operation.rule)) {
            requireExactDecimalFactors()
        }
        return compiler.compile(operation, columns.types, columns.integral).also { issued[it] = true }
    }

    @Synchronized
    override fun start(query: CompiledPlan, budget: RemainingBudget): ExecutionHandle {
        ensureUsable()
        if (budget.remainingMillis <= 0 || budget.statementTimeoutSeconds <= 0) {
            throw ValidationException("TIMEOUT", "Trino validation deadline exhausted")
        }
        if (active != null) throw ValidationException("UNSUPPORTED_CAPABILITY", "Trino validation runs one operation at a time")
        if (issued.remove(query) != true) {
            throw ValidationException("INVALID_PLAN", "Only plans compiled by this validation context may execute")
        }
        val execution = TrinoExecution(connection, query, observer, ::markDamaged, terminalObserver, scanThreshold)
        return object : ExecutionHandle by execution {
            override fun close() = synchronized(this@TrinoRunContext) {
                if (active !== this) return@synchronized
                try {
                    execution.close()
                } catch (error: Exception) {
                    damaged.set(true)
                    throw error
                } finally {
                    active = null
                }
            }
        }.also { active = it }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        issued.clear()
        val closeError = runCatching { active?.close() }.exceptionOrNull()
        try {
            release(damaged.get() || closeError != null)
        } catch (error: Exception) {
            closeError?.let(error::addSuppressed)
            throw error
        }
        if (closeError != null) throw ValidationException("RESOURCE_ERROR", "Failed to close Trino execution", closeError)
    }

    private fun markDamaged() {
        damaged.set(true)
    }

    private fun requireExactDecimalFactors() {
        if (!exactDecimalFactors.isInitialized() && active != null) {
            throw ValidationException("UNSUPPORTED_CAPABILITY", "Trino cannot check decimal arithmetic during an active query")
        }
        val supported = try {
            exactDecimalFactors.value
        } catch (cause: Exception) {
            val error = if (cause is SQLException) trinoFailure(cause) else cause
            val code = (error as? ValidationException)?.code
            if (code in setOf("CONNECTION_ERROR", "CANCEL_UNCONFIRMED", "TIMEOUT") || cause.suppressed.isNotEmpty()) {
                markDamaged()
            }
            throw error
        }
        if (!supported) {
            throw ValidationException("UNSUPPORTED_CAPABILITY", "Trino coordinator does not provide verified exact decimal multiplication")
        }
    }

    private fun ensureUsable() {
        if (closed || damaged.get()) throw ValidationException("CONNECTION_ERROR", "Trino validation context is no longer usable")
    }
}

private data class TrinoColumns(val types: Map<String, SqlColumnKind>, val integral: Set<String>)

private class TrinoMetadata(private val connection: Connection, private val timeout: () -> Int) {
    fun currentSnapshot(relation: RelationRef): Long {
        val dialect = TrinoDialect()
        val catalog = checkNotNull(relation.catalog)
        val tableType = scalar(
            "SELECT table_type FROM ${dialect.quoteIdentifier(catalog)}.information_schema.tables WHERE table_schema = ? AND table_name = ?",
            listOf(BoundValue(relation.schema?.lowercase(Locale.ROOT)), BoundValue(relation.name.lowercase(Locale.ROOT))),
        )
        if (tableType != "BASE TABLE") {
            throw ValidationException("UNSUPPORTED_CONSISTENCY", "Trino snapshot requires a visible direct Iceberg table")
        }
        val connector = scalar(
            "SELECT connector_name FROM system.metadata.catalogs WHERE catalog_name = ?",
            listOf(BoundValue(catalog.lowercase(Locale.ROOT))),
        )
        if (connector != "iceberg") {
            throw ValidationException("UNSUPPORTED_CONSISTENCY", "Trino snapshot requires an Iceberg catalog")
        }
        val refs = dialect.relation(relation.copy(name = "${relation.name}\$refs"))
        return query("SELECT snapshot_id FROM $refs WHERE name = 'main' AND type = 'BRANCH'") { rows ->
            if (rows.next()) {
                val id = rows.getLong(1)
                if (!rows.wasNull() && id >= 0 && !rows.next()) return@query id
            }
            throw ValidationException("UNSUPPORTED_CONSISTENCY", "Iceberg table has no verifiable current main snapshot")
        }
    }

    fun verifyScanThreshold(requested: Long): Long {
        val actual = query("SHOW SESSION LIKE 'query_max_scan_physical_bytes'") { rows ->
            if (rows.next() && rows.getString("Name") == "query_max_scan_physical_bytes") {
                parseDataSize(rows.getString("Value"))
            } else null
        }
        if (actual == null || actual > requested) {
            throw ValidationException("UNSUPPORTED_CAPABILITY", "Coordinator session does not enforce the requested scan threshold")
        }
        return actual
    }

    fun hasExactDecimalFactors(): Boolean = query(
        """
        SELECT CAST(DECIMAL '11.499999999' AS DECIMAL(38,9)) * BIGINT '6' = DECIMAL '68.999999994'
            AND CAST(DECIMAL '10.000000001' AS DECIMAL(38,9)) * CAST(DECIMAL '2.000000001' AS DECIMAL(38,9))
                = DECIMAL '20.000000012000000001'
        """.trimIndent(),
    ) { rows -> rows.next() && rows.getBoolean(1) }

    fun describe(request: ExecutionRequest, dialect: TrinoDialect): TrinoColumns {
        val (source, bindings) = when (val target = request.suite.dataset) {
            is DatasetRef.Relation -> dialect.relation(target.relation) to emptyList()
            is DatasetRef.Query -> "(${target.sql}) AS dq_source" to target.bind.map { name ->
                request.parameters[name] ?: throw ValidationException("INVALID_PARAMETERS", "Native dataset bind is missing")
            }
        }
        return query("SELECT * FROM $source WHERE 1 = 0", bindings) { rows ->
            val metadata = rows.metaData
            val count = metadata.columnCount
            if (count !in 1..256) throw ValidationException("INVALID_RESULT", "Unexpected number of Trino dataset columns")
            val integral = mutableSetOf<String>()
            val types = buildMap<String, SqlColumnKind> {
                for (index in 1..count) {
                    timeout()
                    val label = metadata.getColumnLabel(index)
                    if (label.isBlank() || keys.any { it.equals(label, ignoreCase = true) }) {
                        throw ValidationException("INVALID_RESULT", "Trino dataset columns must have nonempty unique labels")
                    }
                    val jdbcType = metadata.getColumnType(index)
                    if (jdbcType in INTEGRAL_TYPES) integral.add(label)
                    put(label, kind(metadata, index, jdbcType))
                }
            }
            TrinoColumns(types, integral)
        }
    }

    private fun scalar(sql: String, bindings: List<BoundValue>): String? = query(sql, bindings) { rows ->
        if (rows.next()) rows.getString(1).takeUnless { rows.next() } else null
    }

    private fun <T> query(sql: String, bindings: List<BoundValue> = emptyList(), read: (ResultSet) -> T): T {
        timeout()
        return connection.prepareStatement(sql).use { statement ->
            statement.queryTimeout = timeout()
            bindTrino(statement, bindings)
            timeout()
            statement.executeQuery().use { rows ->
                timeout()
                read(rows).also { timeout() }
            }
        }.also { timeout() }
    }

    private fun kind(metadata: ResultSetMetaData, index: Int, jdbcType: Int): SqlColumnKind = when (jdbcType) {
        Types.VARCHAR -> SqlColumnKind.TEXT
        in INTEGRAL_TYPES -> SqlColumnKind.EXACT_NUMBER
        Types.DECIMAL -> {
            val scale = metadata.getScale(index)
            val precision = metadata.getPrecision(index)
            if (scale in 0..9 && precision in 1..38 && precision - scale <= 29) SqlColumnKind.EXACT_NUMBER
            else SqlColumnKind.OTHER
        }
        Types.REAL, Types.FLOAT, Types.DOUBLE -> SqlColumnKind.APPROX_NUMBER
        Types.DATE -> SqlColumnKind.DATE
        Types.BOOLEAN -> SqlColumnKind.BOOLEAN
        Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> {
            // The pinned driver reports JDBC scale 0 for every timestamp. Its type name retains precision.
            val precision = trinoTemporalPrecision(metadata.getColumnTypeName(index))
            if (precision == null || precision !in 0..6) SqlColumnKind.OTHER
            else if (jdbcType == Types.TIMESTAMP) SqlColumnKind.LOCAL_DATE_TIME
            else SqlColumnKind.TIMESTAMP
        }
        else -> SqlColumnKind.OTHER
    }

    private fun parseDataSize(value: String?): Long? {
        val match = DATA_SIZE.matchEntire(value?.trim().orEmpty()) ?: return null
        val magnitude = match.groupValues[1].toBigDecimal()
        val exponent = SIZE_UNITS.indexOf(match.groupValues[2].uppercase(Locale.ROOT))
        if (exponent < 0) return null
        return runCatching { magnitude.multiply(BigDecimal(1024).pow(exponent)).longValueExact() }
            .getOrNull()?.takeIf { it > 0 }
    }

    private companion object {
        val INTEGRAL_TYPES = setOf(Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT)
        val DATA_SIZE = Regex("(\\d+(?:\\.\\d+)?)[ ]*([A-Za-z]+)")
        val SIZE_UNITS = listOf("B", "KB", "MB", "GB", "TB", "PB")
    }
}

private fun requiresExactDecimalFactors(rule: RuleSpec): Boolean = rule.options["semantics"] != "native" && when (rule.type) {
    "null_ratio_between", "rolling_mean_deviation", "previous_period_change" -> true
    "aggregate_between" -> (rule.options["aggregate"] as? String).equals("avg", ignoreCase = true)
    else -> false
}
