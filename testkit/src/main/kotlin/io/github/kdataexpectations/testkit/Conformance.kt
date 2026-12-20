package io.github.kdataexpectations.testkit

import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.sql.BuiltInRules
import java.io.PrintWriter
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Instant
import java.time.Duration
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.TimeZone
import java.util.logging.Logger
import javax.sql.DataSource

/** Small, independent writer/reader data source for the real-database contract fixtures. */
class FixtureDataSource(
    private val url: String,
    private val user: String,
    private val password: String,
) : DataSource {
    override fun getConnection(): Connection = DriverManager.getConnection(url, user, password)
    override fun getConnection(username: String, password: String): Connection =
        DriverManager.getConnection(url, username, password)
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(out: PrintWriter?) = Unit
    override fun setLoginTimeout(seconds: Int) = Unit
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): Logger = Logger.getGlobal()
    override fun <T> unwrap(iface: Class<T>): T = if (iface.isInstance(this)) {
        iface.cast(this)
    } else {
        throw SQLException("Not a wrapper for ${iface.name}")
    }
    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this)
}

object Conformance {
    val baseInstant: Instant = Instant.parse("2025-01-01T00:00:00Z")
    private val registry = RuleRegistry.of(BuiltInRules.providers())

    data class Expected(val status: ValidationStatus, val violations: Long? = null)

    internal fun time(hour: Long): Instant = baseInstant.plusSeconds(hour * 3600)

    private val measurements = listOf(
        Measurement(1, "A", 0, "10", "ABC", 1, 2),
        Measurement(2, "A", 1, null, "abc", 2, 1),
        Measurement(2, "A", 2, "30", "ABC ", 3, 3),
        Measurement(3, "B", 2, "20", "É", 4, 5),
        Measurement(4, "B", 3, "-1", "é", 5, 5),
    )
    private val histories = mapOf(
        "A" to listOf(0L to 100, 1L to 100, 2L to 100, 3L to 120),
        "B" to listOf(0L to 100, 1L to 100, 2L to 100, 3L to 80),
        "C" to listOf(0L to 0, 1L to 0, 2L to 0, 3L to 5),
        "D" to listOf(2L to 100, 3L to 120),
    )

    fun seed(writer: DataSource, mysql: Boolean) {
        val engine = if (mysql) " ENGINE=InnoDB" else ""
        // The fixture's timestamp fields represent UTC, with a fixed six-digit precision.
        val timeType = if (mysql) "DATETIME(6)" else "TIMESTAMP(6)"
        writer.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE measurements (" +
                        "id BIGINT, series_id VARCHAR(32), observed_at $timeType, " +
                        "amount DECIMAL(20,4), category VARCHAR(64), low_amount DECIMAL(20,4), " +
                        "high_amount DECIMAL(20,4))$engine"
                )
                statement.executeUpdate(
                    "CREATE TABLE observations (series_id VARCHAR(32), observed_at $timeType, " +
                        "amount DECIMAL(20,4))$engine"
                )
                if (mysql) statement.executeUpdate("CREATE TABLE legacy_rows (id INT) ENGINE=MyISAM")
                statement.executeUpdate("CREATE VIEW measurement_view AS SELECT * FROM measurements")
            }
            connection.prepareStatement("INSERT INTO measurements VALUES (?, ?, ?, ?, ?, ?, ?)").use { statement ->
                measurements.forEach { row ->
                    statement.setLong(1, row.id)
                    statement.setString(2, row.series)
                    statement.setTimestamp(3, Timestamp.from(time(row.hour)), utcCalendar())
                    statement.setBigDecimal(4, row.amount?.let(::BigDecimal))
                    statement.setString(5, row.category)
                    statement.setInt(6, row.low)
                    statement.setInt(7, row.high)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
            connection.prepareStatement("INSERT INTO observations VALUES (?, ?, ?)").use { statement ->
                histories.forEach { (series, observations) ->
                    observations.forEach { (hour, value) ->
                        statement.setString(1, series)
                        statement.setTimestamp(2, Timestamp.from(time(hour)), utcCalendar())
                        statement.setBigDecimal(3, BigDecimal(value))
                        statement.addBatch()
                    }
                }
                statement.executeBatch()
            }
        }
    }

    /** Seed the same measurements using two Iceberg commits in the connection's selected schema. */
    fun seedIceberg(writer: DataSource) {
        val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)
        fun timestamp(hour: Long) = "TIMESTAMP '${format.format(time(hour))}'"
        val values = measurements.joinToString { row ->
            "(${row.id}, '${row.series}', ${timestamp(row.hour)}, ${row.amount ?: "NULL"}, " +
                "'${row.category}', ${row.low}, ${row.high})"
        }
        val observations = histories.flatMap { (series, rows) ->
            rows.map { (hour, value) -> "('$series', ${timestamp(hour)}, $value)" }
        }.joinToString()
        writer.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("""
                    CREATE TABLE measurements (
                        id BIGINT, series_id VARCHAR(32), observed_at TIMESTAMP(6),
                        amount DECIMAL(20,4), category VARCHAR(64), low_amount DECIMAL(20,4), high_amount DECIMAL(20,4)
                    )
                """.trimIndent())
                statement.executeUpdate("CREATE TABLE observations (series_id VARCHAR(32), observed_at TIMESTAMP(6), amount DECIMAL(20,4))")
                statement.executeUpdate("INSERT INTO measurements VALUES $values")
                statement.executeUpdate("INSERT INTO observations VALUES $observations")
                statement.executeUpdate("CREATE VIEW measurement_view AS SELECT * FROM measurements")
            }
        }
    }

    private data class Measurement(
        val id: Long,
        val series: String,
        val hour: Long,
        val amount: String?,
        val category: String,
        val low: Int,
        val high: Int,
    )

    private fun utcCalendar() = Calendar.getInstance(TimeZone.getTimeZone("UTC"))

    internal fun spec(id: String, type: String, vararg options: Pair<String, Any?>): RuleSpec =
        RuleSpec(id, type, linkedMapOf(*options))

    fun validate(
        adapter: DataPlatformAdapter,
        suite: SuiteSpec,
        parameters: Map<String, Any?> = emptyMap(),
        budget: RunBudget = RunBudget(),
    ): ValidationReport {
        val validator = Validator(
            DataSourceRegistry.of("fixture" to adapter),
            registry,
            StaticConfigSource(ConfigSnapshot(listOf(suite), "fixture")),
        )
        return validator.validate(ValidationRequest(suite.id, parameters, time(4), budget))
    }

    fun standardSuite(
        relationName: String,
        schema: String,
        consistency: ConsistencyMode = ConsistencyMode.SNAPSHOT,
        catalog: String? = null,
    ): SuiteSpec = SuiteSpec(
        "standard",
        "fixture",
        DatasetRef.Relation(RelationRef(relationName, schema, catalog)),
        listOf(
            spec("row-count", "row_count_between", "min" to 5, "max" to 5),
            spec("group-count", "grouped_row_count_between", "groupBy" to listOf("series_id"), "min" to 2, "max" to 2),
            spec("not-null", "not_null", "column" to "amount"),
            spec("null-ratio", "null_ratio_between", "column" to "amount", "min" to BigDecimal("0.2"), "max" to BigDecimal("0.2")),
            spec("range", "values_between", "column" to "amount", "min" to 0, "max" to 20),
            spec("set", "values_in_set", "column" to "category", "values" to listOf("ABC")),
            spec("pair", "column_pair_comparison", "left" to "low_amount", "right" to "high_amount", "op" to "le"),
            spec("unique", "unique", "column" to "id"),
            spec("compound", "compound_unique", "columns" to listOf("series_id", "id")),
            spec("sum", "aggregate_between", "aggregate" to "sum", "column" to "amount", "min" to 59, "max" to 59),
            spec("exists", "column_exists", "column" to "amount"),
            spec("columns", "required_columns", "columns" to listOf("series_id", "missing_column")),
            spec("freshness", "freshness", "column" to "observed_at", "maxAge" to "PT1H"),
        ),
        consistency = consistency,
    )

    fun verifyStandard(adapter: DataPlatformAdapter, schema: String, catalog: String? = null) {
        expect(
            validate(adapter, standardSuite("measurements", schema, catalog = catalog)),
            mapOf(
                "row-count" to Expected(ValidationStatus.PASS, 0),
                "group-count" to Expected(ValidationStatus.FAIL, 1),
                "not-null" to Expected(ValidationStatus.FAIL, 1),
                "null-ratio" to Expected(ValidationStatus.PASS, 0),
                "range" to Expected(ValidationStatus.FAIL, 2),
                "set" to Expected(ValidationStatus.FAIL, 4),
                "pair" to Expected(ValidationStatus.FAIL, 1),
                "unique" to Expected(ValidationStatus.FAIL, 2),
                "compound" to Expected(ValidationStatus.FAIL, 2),
                "sum" to Expected(ValidationStatus.PASS, 0),
                "exists" to Expected(ValidationStatus.PASS, 0),
                "columns" to Expected(ValidationStatus.FAIL, 1),
                "freshness" to Expected(ValidationStatus.PASS, 0),
            ),
        )
    }

    fun verifyTimeSeries(adapter: DataPlatformAdapter, schema: String, catalog: String? = null) {
        val options = mapOf(
            "column" to "amount",
            "partitionBy" to listOf("series_id"),
            "orderBy" to listOf("observed_at"),
            "previousRows" to 3,
            "minBaselineSamples" to 3,
            "thresholdPercent" to 20,
            "direction" to "both",
        )
        val suite = SuiteSpec(
            "time-series", "fixture", DatasetRef.Relation(RelationRef("observations", schema, catalog)),
            listOf(
                RuleSpec("rolling", "rolling_mean_deviation", options),
                RuleSpec("above", "rolling_mean_deviation", options + ("direction" to "above")),
                RuleSpec("below", "rolling_mean_deviation", options + ("direction" to "below")),
                spec(
                    "period", "previous_period_change", "aggregate" to "avg",
                    "column" to "amount", "groupBy" to listOf("series_id"),
                    "thresholdPercent" to 20, "direction" to "both"
                ),
            ),
            ScopeSpec("observed_at", "from", "until"),
            mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT),
        )
        val parameters = mapOf("from" to time(3), "until" to time(4))
        for (mode in ConsistencyMode.entries) {
            expect(
                validate(adapter, suite.copy(consistency = mode), parameters),
                mapOf(
                    "rolling" to Expected(ValidationStatus.FAIL, 2),
                    "above" to Expected(ValidationStatus.FAIL, 1),
                    "below" to Expected(ValidationStatus.FAIL, 1),
                    "period" to Expected(ValidationStatus.FAIL, 3),
                ),
            )
        }
    }

    fun verifyBuckets(adapter: DataPlatformAdapter, schema: String, catalog: String? = null) {
        val suite = SuiteSpec(
            "buckets", "fixture", DatasetRef.Relation(RelationRef("measurements", schema, catalog)),
            listOf(spec("coverage", "required_time_buckets", "timestampColumn" to "observed_at", "bucket" to "hour")),
            ScopeSpec("observed_at", "from", "until"),
            mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT),
        )
        expect(
            validate(adapter, suite, mapOf("from" to time(0), "until" to time(5))),
            mapOf("coverage" to Expected(ValidationStatus.FAIL, 1)),
        )
    }

    fun verifyNative(adapter: DataPlatformAdapter, schema: String, platform: String, catalog: String? = null) {
        val query = DatasetRef.Query(platform, "SELECT id, category FROM measurements WHERE category = ?", listOf("label"))
        val suite = SuiteSpec(
            "bound-query", "fixture", query,
            listOf(spec("count", "row_count_between", "min" to 0, "max" to 0)),
            parameters = mapOf("label" to ParameterType.STRING), consistency = ConsistencyMode.STATEMENT,
        )
        val injection = mapOf("label" to "ABC' OR 1=1 --")
        expect(validate(adapter, suite, injection), mapOf("count" to Expected(ValidationStatus.PASS, 0)))
        check(validate(adapter, suite.copy(consistency = ConsistencyMode.SNAPSHOT), injection).status == ValidationStatus.ERROR) {
            "Snapshot mode must reject opaque SQL"
        }
        val custom = SuiteSpec(
            "native", "fixture", DatasetRef.Relation(RelationRef("measurements", schema, catalog)),
            listOf(spec("custom", "unexpected_rows", "platform" to platform,
                "effectiveTarget" to "measurements", "sql" to "SELECT id FROM measurements WHERE amount > ?", "bind" to listOf("limit"))),
            parameters = mapOf("limit" to ParameterType.INTEGER), consistency = ConsistencyMode.STATEMENT,
        )
        expect(validate(adapter, custom, mapOf("limit" to 20L)), mapOf("custom" to Expected(ValidationStatus.FAIL, 1)))
        check(validate(adapter, suite.copy(dataset = query.copy(sql = "SELECT id FROM measurements; DROP TABLE measurements")), injection).status == ValidationStatus.ERROR)
        check(validate(adapter, suite.copy(dataset = query.copy(platform = "unsupported")), injection).status == ValidationStatus.ERROR)
        verifyDatasetContracts(adapter, schema, platform, catalog)
    }

    fun verifyCustomProvider(
        adapter: DataPlatformAdapter,
        disabledAdapter: DataPlatformAdapter,
        schema: String,
        platform: String,
        catalog: String? = null,
    ) {
        val provider = object : RuleProvider {
            override val type = "custom_threshold"
            override fun validate(rule: RuleSpec) = Unit
            override fun plan(rule: RuleSpec, request: ExecutionRequest): PlanOperation {
                val sql = "SELECT COUNT(*) AS violations FROM measurements WHERE amount > ?"
                val native = if (rule.id == "direct") {
                    NativeQueryPlan(platform, sql, emptyList(), "measurements",
                        boundValues = listOf(BoundValue(BigDecimal("20"), ParameterType.DECIMAL)))
                } else {
                    NativeQueryPlan(platform, sql, listOf("limit"), "measurements")
                }
                return PlanOperation(rule, request, native = native)
            }

            override fun evaluate(rule: RuleSpec, result: QueryResult): RuleOutcome =
                RuleOutcome(violations = (result.rows.single().values.single() as Number).toLong())
        }
        val suite = SuiteSpec("custom-provider", "fixture", DatasetRef.Relation(RelationRef("measurements", schema, catalog)),
            listOf(RuleSpec("named", provider.type), RuleSpec("direct", provider.type)),
            parameters = mapOf("limit" to ParameterType.DECIMAL), consistency = ConsistencyMode.STATEMENT)
        fun report(source: DataPlatformAdapter, spec: SuiteSpec = suite): ValidationReport {
            val validator = Validator(DataSourceRegistry.of("fixture" to source),
                RuleRegistry.of(BuiltInRules.providers() + provider),
                StaticConfigSource(ConfigSnapshot(listOf(spec), "extension")))
            return validator.validate(ValidationRequest(spec.id, mapOf("limit" to BigDecimal("20")), time(4)))
        }
        expect(report(adapter), mapOf("named" to Expected(ValidationStatus.FAIL, 1), "direct" to Expected(ValidationStatus.FAIL, 1)))
        check(report(disabledAdapter).status == ValidationStatus.ERROR)
        check(report(adapter, suite.copy(consistency = ConsistencyMode.SNAPSHOT)).status == ValidationStatus.ERROR)
    }

    fun verifyAliasAndPrecision(adapter: DataPlatformAdapter, writer: DataSource, schema: String, mysql: Boolean) {
        val engine = if (mysql) " ENGINE=InnoDB" else ""
        val timeType = if (mysql) "DATETIME(6)" else "TIMESTAMP(6)"
        writer.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE alias_buckets (observed_at $timeType, dq_start $timeType, dq_end $timeType)$engine")
                statement.executeUpdate(
                    "INSERT INTO alias_buckets VALUES ('2025-01-01 00:00:00', '2025-01-01 00:00:00', '2025-01-01 02:00:00')"
                )
                statement.executeUpdate("CREATE TABLE alias_periods (dq_period VARCHAR(32), dq_input_0 DECIMAL(20,4), observed_at $timeType)$engine")
                statement.executeUpdate(
                    "INSERT INTO alias_periods VALUES ('A',100,'2025-01-01 00:00:00'), ('A',120,'2025-01-01 01:00:00')"
                )
                statement.executeUpdate("CREATE TABLE exact_numbers (amount DECIMAL(38,9))$engine")
                statement.executeUpdate("INSERT INTO exact_numbers VALUES (9007199254740993.000000001)")
            }
        }
        val scope = ScopeSpec("observed_at", "from", "until")
        val params = mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT)
        val buckets = SuiteSpec("alias-buckets", "fixture", DatasetRef.Relation(RelationRef("alias_buckets", schema)),
            listOf(spec("coverage", "required_time_buckets", "timestampColumn" to "observed_at", "bucket" to "hour")),
            scope, params)
        expect(validate(adapter, buckets, mapOf("from" to time(0), "until" to time(2))),
            mapOf("coverage" to Expected(ValidationStatus.FAIL, 1)))
        val periods = SuiteSpec("alias-periods", "fixture", DatasetRef.Relation(RelationRef("alias_periods", schema)),
            listOf(spec("change", "previous_period_change", "aggregate" to "avg", "column" to "dq_input_0",
                "groupBy" to listOf("dq_period"), "thresholdPercent" to 20, "direction" to "both")), scope, params)
        expect(validate(adapter, periods, mapOf("from" to time(1), "until" to time(2))),
            mapOf("change" to Expected(ValidationStatus.FAIL, 1)))
        val range = spec("precision", "values_between", "column" to "amount", "max" to BigDecimal("9007199254740992"))
        val precision = SuiteSpec("exact", "fixture", DatasetRef.Relation(RelationRef("exact_numbers", schema)), listOf(range))
        expect(validate(adapter, precision), mapOf("precision" to Expected(ValidationStatus.FAIL, 1)))
        val adjacent = range.copy(options = range.options + ("max" to BigDecimal("9007199254740993.000000000")))
        val exact = range.copy(options = range.options + ("max" to BigDecimal("9007199254740993.000000001")))
        expect(validate(adapter, precision.copy(rules = listOf(adjacent))), mapOf("precision" to Expected(ValidationStatus.FAIL, 1)))
        expect(validate(adapter, precision.copy(rules = listOf(exact))), mapOf("precision" to Expected(ValidationStatus.PASS, 0)))
        val tooPrecise = range.copy(options = range.options + ("max" to BigDecimal("9007199254740993.0000000001")))
        val invalid = validate(adapter, precision.copy(rules = listOf(tooPrecise)))
        check(invalid.executionErrorCode == "INVALID_CONFIG" && invalid.configError?.contains("DECIMAL(38,9)") == true) { "$invalid" }
        val approximate = range.copy(options = range.options + ("max" to 9007199254740992.0))
        check(validate(adapter, precision.copy(rules = listOf(approximate))).status == ValidationStatus.ERROR)
    }

    fun verifySamples(adapter: DataPlatformAdapter, schema: String, platform: String, catalog: String? = null) {
        val suite = SuiteSpec(
            "samples", "fixture", DatasetRef.Relation(RelationRef("measurements", schema, catalog)),
            listOf(
                spec("not-null", "not_null", "column" to "amount").copy(sampleLimit = 1, sampleColumns = listOf("id")),
                spec("range", "values_between", "column" to "amount", "min" to 0, "max" to 20)
                    .copy(sampleLimit = 1, sampleColumns = listOf("id", "amount")),
                spec("custom", "unexpected_rows", "platform" to platform, "effectiveTarget" to "measurements",
                    "sql" to "SELECT id, amount FROM measurements WHERE amount > ?", "bind" to listOf("limit"))
                    .copy(sampleLimit = 1, sampleColumns = listOf("id")),
            ),
            parameters = mapOf("limit" to ParameterType.INTEGER), consistency = ConsistencyMode.STATEMENT,
        )
        val report = validate(adapter, suite, mapOf("limit" to 0L))
        expect(report, mapOf(
            "not-null" to Expected(ValidationStatus.FAIL, 1),
            "range" to Expected(ValidationStatus.FAIL, 2),
            "custom" to Expected(ValidationStatus.FAIL, 3),
        ))
        report.results.forEachIndexed { index, result ->
            check(result.samples.size == 1) { "Sample cap was not respected for ${result.id}: $result" }
            check(result.samples.single().keys == suite.rules[index].sampleColumns.toSet()) {
                "Unrequested column leaked into diagnostic sample"
            }
        }
    }

    fun verifyExecutionBoundary(adapter: DataPlatformAdapter, schema: String) {
        val suite = SuiteSpec(
            "boundary", "fixture", DatasetRef.Relation(RelationRef("measurements", schema)),
            listOf(spec("count", "row_count_between", "min" to 5, "max" to 5)),
        )
        val required = validate(adapter, suite, budget = RunBudget(required = true))
        check(required.status == ValidationStatus.ERROR && required.executionErrorCode == "UNSUPPORTED_CAPABILITY") {
            "Generic JDBC source must reject a required hard deadline: $required"
        }
        adapter.open(ExecutionRequest(suite, null, emptyMap(), time(4), RunBudget())).use { context ->
            val failure = runCatching {
                context.start(CompiledPlan("DELETE FROM measurements"), RemainingBudget(30_000, 30))
            }.exceptionOrNull()
            check(failure is ValidationException && failure.code == "INVALID_PLAN") {
                "Forged uncompiled statement must be rejected"
            }
        }
    }

    /**
     * Synthetic, reproducible query-cost probe; it records actual engine evidence,
     * rather than enforcing a latency SLA that depends on host workload and hardware.
     */
    fun verifyPerformance(adapter: DataPlatformAdapter, writer: DataSource, schema: String, mysql: Boolean) {
        val engine = if (mysql) " ENGINE=InnoDB" else ""
        val timeType = if (mysql) "DATETIME(6)" else "TIMESTAMP(6)"
        val timestamp = if (mysql) {
            "TIMESTAMPADD(SECOND, seq, TIMESTAMP '2025-01-01 00:00:00')"
        } else {
            "DATEADD('SECOND', seq, TIMESTAMP '2025-01-01 00:00:00')"
        }
        writer.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE perf_digits (n INT NOT NULL)$engine")
                statement.executeUpdate("INSERT INTO perf_digits VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9)")
                statement.executeUpdate("CREATE TABLE perf_observations (id BIGINT PRIMARY KEY, observed_at $timeType NOT NULL, amount DECIMAL(20,4) NOT NULL)$engine")
                statement.executeUpdate(
                    """
                    INSERT INTO perf_observations
                    SELECT seq, $timestamp, 100 FROM (
                      SELECT a.n*10000+b.n*1000+c.n*100+d.n*10+e.n AS seq
                      FROM perf_digits a CROSS JOIN perf_digits b CROSS JOIN perf_digits c
                      CROSS JOIN perf_digits d CROSS JOIN perf_digits e
                    ) AS sequence_values
                    """.trimIndent(),
                )
                statement.executeUpdate("CREATE INDEX perf_time_idx ON perf_observations (observed_at)")
            }
        }
        val start = baseInstant.plusSeconds(96_400)
        val end = baseInstant.plusSeconds(100_000)
        val rules = listOf(
            spec("indexed-window", "row_count_between", "min" to 3600, "max" to 3600),
            spec("scoped-unique", "unique", "column" to "id"),
            spec("rolling-window", "rolling_mean_deviation", "column" to "amount",
                "orderBy" to listOf("observed_at"), "previousRows" to 3, "thresholdPercent" to 20),
        )
        for (rule in rules) {
            val suite = SuiteSpec(
                "performance", "fixture", DatasetRef.Relation(RelationRef("perf_observations", schema)),
                listOf(rule), ScopeSpec("observed_at", "from", "until"),
                mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT),
            )
            val now = System.nanoTime()
            val report = validate(adapter, suite, mapOf("from" to start, "until" to end))
            val elapsed = (System.nanoTime() - now) / 1_000_000
            expect(report, mapOf(rule.id to Expected(ValidationStatus.PASS, 0)))
            val request = ExecutionRequest(suite, ResolvedScope("observed_at", start, end, ZoneOffset.UTC),
                mapOf("from" to BoundValue(start), "until" to BoundValue(end)), end, RunBudget())
            val compiled = adapter.open(request).use { context ->
                val provider = BuiltInRules.providers().first { it.type == rule.type }
                context.compile(provider.plan(rule, request))
            }
            val explain = writer.connection.use { connection ->
                connection.prepareStatement("EXPLAIN ${compiled.sql}").use { statement ->
                    compiled.bindings.forEachIndexed { index, bound ->
                        if (bound.value is Instant) {
                            statement.setTimestamp(index + 1, Timestamp.from(bound.value as Instant), utcCalendar())
                        } else {
                            statement.setObject(index + 1, bound.value)
                        }
                    }
                    statement.executeQuery().use { rows ->
                        buildList {
                            while (rows.next()) add((1..rows.metaData.columnCount).joinToString(" | ") { rows.getString(it) ?: "NULL" })
                        }.joinToString("\n")
                    }
                }
            }
            check(explain.isNotBlank())
            println("PERF ${report.platformVersion}: rule=${rule.id}, seedRows=100000, scopeRows=3600, validationQueries=${report.results.single().executionIds.size}, elapsedMillis=$elapsed\nEXPLAIN:\n$explain")
        }
    }

    fun verifyDeadline(adapter: DataPlatformAdapter, schema: String, platform: String) {
        val expensive = DatasetRef.Query(platform,
            "SELECT a.id FROM perf_observations a CROSS JOIN perf_observations b WHERE MOD(a.id*b.id, 1000000007) = 1")
        val suite = SuiteSpec("timeout", "fixture", expensive,
            listOf(spec("expensive", "row_count_between", "min" to 0)),
            consistency = ConsistencyMode.STATEMENT)
        val report = validate(adapter, suite, budget = RunBudget(
            timeout = Duration.ofSeconds(4), statementTimeout = Duration.ofSeconds(1)
        ))
        check(report.status == ValidationStatus.ERROR) { "Expected expensive query to exceed execution budget: $report" }
        check(report.executionErrorCode in setOf("CANCEL_UNCONFIRMED", "TIMEOUT") ||
            report.results.any { it.code in setOf("CANCEL_UNCONFIRMED", "TIMEOUT") }) {
            "Expected timeout or unconfirmed cancellation, got: $report"
        }
        val healthySuite = SuiteSpec("after-timeout", "fixture",
            DatasetRef.Relation(RelationRef("measurements", schema)),
            listOf(spec("healthy", "row_count_between", "min" to 5, "max" to 5)))
        expect(validate(adapter, healthySuite), mapOf("healthy" to Expected(ValidationStatus.PASS, 0)))
    }

    fun verifySnapshot(
        adapter: DataPlatformAdapter,
        writer: DataSource,
        schema: String,
    ) {
        val rule = spec("count", "row_count_between", "min" to 5, "max" to 5)
        val suite = SuiteSpec("snapshot", "fixture", DatasetRef.Relation(RelationRef("measurements", schema)), listOf(rule))
        val snapshotRequest = ExecutionRequest(suite, null, emptyMap(), time(4), RunBudget())
        val budget = RemainingBudget(30_000, 30)
        fun evaluate(context: RunContext): RuleOutcome {
            val provider = BuiltInRules.providers().first { it.type == rule.type }
            val compiled = context.compile(provider.plan(rule, snapshotRequest))
            return context.start(compiled, budget).use { handle ->
                provider.evaluate(rule, handle.awaitOutcome(budget))
            }
        }
        adapter.open(snapshotRequest).use { context ->
            check(evaluate(context).violations == 0L)
            writer.connection.use { connection ->
                connection.createStatement().use { it.executeUpdate("INSERT INTO measurements (id) VALUES (999)") }
            }
            check(evaluate(context).violations == 0L) { "Snapshot changed during validation" }
        }
        try {
            val report = validate(adapter, suite)
            expect(report, mapOf("count" to Expected(ValidationStatus.FAIL, 1)))
        } finally {
            writer.connection.use { connection ->
                connection.createStatement().use { it.executeUpdate("DELETE FROM measurements WHERE id = 999") }
            }
        }
    }

    fun verifySnapshotSamples(adapter: DataPlatformAdapter, writer: DataSource, schema: String, mysql: Boolean) {
        val engine = if (mysql) " ENGINE=InnoDB" else ""
        writer.connection.use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE snapshot_samples (id INT, amount DECIMAL(20,4))$engine")
                it.executeUpdate("INSERT INTO snapshot_samples VALUES (1,-1),(2,-2),(3,5)")
            }
        }
        val rule = spec("range", "values_between", "column" to "amount", "min" to 0)
            .copy(sampleLimit = 20, sampleColumns = listOf("id"))
        val suite = SuiteSpec("snapshot-samples", "fixture",
            DatasetRef.Relation(RelationRef("snapshot_samples", schema)), listOf(rule))
        val request = ExecutionRequest(suite, null, emptyMap(), time(4), RunBudget())
        val provider = BuiltInRules.providers().first { it.type == rule.type }
        val budget = RemainingBudget(30_000, 30)
        fun evaluate(context: RunContext): RuleOutcome {
            val compiled = context.compile(provider.plan(rule, request))
            return context.start(compiled, budget).use { provider.evaluate(rule, it.awaitOutcome(budget)) }
        }
        fun verifySample(outcome: RuleOutcome, expected: Set<Long>) {
            check(outcome.violations == 2L && outcome.targetCount == 3L)
            check(outcome.samples.map { (it.getValue("id") as Number).toLong() }.toSet() == expected) {
                "Sample and total do not represent the expected snapshot: $outcome"
            }
        }
        adapter.open(request).use { context ->
            verifySample(evaluate(context), setOf(1L, 2L))
            writer.connection.use { connection ->
                connection.autoCommit = false
                connection.createStatement().use {
                    it.executeUpdate("DELETE FROM snapshot_samples WHERE id=1")
                    it.executeUpdate("INSERT INTO snapshot_samples VALUES (4,-4)")
                }
                connection.commit()
            }
            verifySample(evaluate(context), setOf(1L, 2L))
        }
        val after = validate(adapter, suite.copy(consistency = ConsistencyMode.STATEMENT)).results.single()
        check(after.status == ValidationStatus.FAIL && after.violations == 2L && after.targetCount == 3L)
        check(after.samples.map { (it.getValue("id") as Number).toLong() }.toSet() == setOf(2L, 4L))
    }

    fun verifyAnomalyEdges(adapter: DataPlatformAdapter, writer: DataSource, schema: String, mysql: Boolean) {
        val engine = if (mysql) " ENGINE=InnoDB" else ""
        val timeType = if (mysql) "DATETIME(6)" else "TIMESTAMP(6)"
        writer.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE anomaly_edges (series_id VARCHAR(32), observed_at $timeType, amount DECIMAL(20,4))$engine")
                statement.executeUpdate("""
                    INSERT INTO anomaly_edges VALUES
                    ('negative','2025-01-01 00:00:00',-100),('negative','2025-01-01 01:00:00',-100),
                    ('negative','2025-01-01 02:00:00',-100),('negative','2025-01-01 03:00:00',-80),
                    ('repeat','2025-01-01 00:00:00',1),('repeat','2025-01-01 01:00:00',1),
                    ('repeat','2025-01-01 02:00:00',2),('repeat','2025-01-01 03:00:00',2),
                    ('zero','2025-01-01 00:00:00',0),('zero','2025-01-01 01:00:00',0),
                    ('zero','2025-01-01 02:00:00',0),('zero','2025-01-01 03:00:00',1)
                """.trimIndent())
                statement.executeUpdate("CREATE TABLE rolling_key_guard (series_id VARCHAR(32), observed_at $timeType, amount DECIMAL(20,4))$engine")
                statement.executeUpdate("CREATE VIEW rolling_key_guard_view AS SELECT * FROM rolling_key_guard")
                statement.executeUpdate("""
                    INSERT INTO rolling_key_guard VALUES
                    ('A','2025-01-01 00:00:00',100),('A','2025-01-01 01:00:00',100),
                    ('A','2025-01-01 02:00:00',100),('A','2025-01-01 03:00:00',100)
                """.trimIndent())
                statement.executeUpdate("CREATE TABLE period_edges (series_id VARCHAR(32), observed_at $timeType, amount DECIMAL(20,4))$engine")
                statement.executeUpdate("""
                    INSERT INTO period_edges VALUES
                    ('disappeared','2025-01-01 02:00:00',100),
                    ('arrived','2025-01-01 03:00:00',100),
                    ('stable','2025-01-01 02:00:00',100),('stable','2025-01-01 03:00:00',100)
                """.trimIndent())
            }
        }
        val scope = ScopeSpec("observed_at", "from", "until")
        val params = mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT)
        val values = mapOf("from" to time(3), "until" to time(4))
        val options = mapOf(
            "column" to "amount", "partitionBy" to listOf("series_id"), "orderBy" to listOf("observed_at"),
            "previousRows" to 3, "minBaselineSamples" to 3, "thresholdPercent" to 20, "direction" to "above",
        )
        fun rolling(id: String, vararg extras: Pair<String, Any?>) =
            RuleSpec(id, "rolling_mean_deviation", options + extras)
        val suite = SuiteSpec(
            "anomaly-edges", "fixture", DatasetRef.Relation(RelationRef("anomaly_edges", schema)),
            listOf(
                rolling("exact-negative"),
                rolling("above-negative", "thresholdPercent" to BigDecimal("20.000000001")),
                rolling("exact-repeat", "thresholdPercent" to 50),
                rolling("above-repeat", "thresholdPercent" to BigDecimal("50.000000001")),
                rolling("zero-fail", "thresholdPercent" to 50, "zeroBaselinePolicy" to "fail"),
                rolling("zero-absolute", "thresholdPercent" to 50, "zeroBaselinePolicy" to "absolute", "absoluteTolerance" to 1),
                rolling("zero-absolute-safe", "thresholdPercent" to 50, "zeroBaselinePolicy" to "absolute", "absoluteTolerance" to 2),
            ), scope, params,
        )
        expect(validate(adapter, suite, values), mapOf(
            "exact-negative" to Expected(ValidationStatus.FAIL, 2),
            "above-negative" to Expected(ValidationStatus.FAIL, 1),
            "exact-repeat" to Expected(ValidationStatus.FAIL, 1),
            "above-repeat" to Expected(ValidationStatus.SKIPPED, 0),
            "zero-fail" to Expected(ValidationStatus.FAIL, 2),
            "zero-absolute" to Expected(ValidationStatus.FAIL, 2),
            "zero-absolute-safe" to Expected(ValidationStatus.FAIL, 1),
        ))
        val periodOptions = mapOf(
            "aggregate" to "avg", "column" to "amount", "groupBy" to listOf("series_id"),
            "thresholdPercent" to 20, "direction" to "both",
        )
        val periods = SuiteSpec("period-groups", "fixture", DatasetRef.Relation(RelationRef("period_edges", schema)),
            listOf(RuleSpec("missing-skip", "previous_period_change", periodOptions),
                RuleSpec("missing-fail", "previous_period_change", periodOptions + ("missingBaselinePolicy" to "fail"))),
            scope, params)
        val periodReport = validate(adapter, periods, values)
        expect(periodReport, mapOf("missing-skip" to Expected(ValidationStatus.FAIL, 1),
            "missing-fail" to Expected(ValidationStatus.FAIL, 2)))
        check(periodReport.results.first().skippedCount == 1L)

        // The statement-mode plan is compiled before a writer commits a duplicate key.
        // The subsequent calculation must see the duplicate in the same statement, rather
        // than trust an earlier key check. A later deletion restores the valid result.
        val guardRule = rolling("guard")
        val guard = SuiteSpec("guard", "fixture", DatasetRef.Relation(RelationRef("rolling_key_guard", schema)),
            listOf(guardRule), scope, params, ConsistencyMode.STATEMENT)
        expect(validate(adapter, guard, values), mapOf("guard" to Expected(ValidationStatus.PASS, 0)))
        val request = ExecutionRequest(guard, ResolvedScope("observed_at", time(3), time(4), ZoneOffset.UTC),
            values.mapValues { BoundValue(it.value) }, time(4), RunBudget())
        val provider = BuiltInRules.providers().first { it.type == guardRule.type }
        val budget = RemainingBudget(30_000, 30)
        val view = guard.copy(dataset = DatasetRef.Relation(RelationRef("rolling_key_guard_view", schema)))
        for (statementSuite in listOf(guard, view)) {
            val statementRequest = request.copy(suite = statementSuite)
            adapter.open(statementRequest).use { context ->
                val compiled = context.compile(provider.plan(guardRule, statementRequest))
                writer.connection.use { connection ->
                    connection.autoCommit = false
                    connection.createStatement().use {
                        it.executeUpdate("INSERT INTO rolling_key_guard VALUES ('A','2025-01-01 03:00:00',101)")
                    }
                    // The statement overlapping uncommitted writes sees coherent committed data.
                    expect(validate(adapter, statementSuite, values), mapOf("guard" to Expected(ValidationStatus.PASS, 0)))
                    connection.commit()
                }
                val error = runCatching {
                    context.start(compiled, budget).use { provider.evaluate(guardRule, it.awaitOutcome(budget)) }
                }.exceptionOrNull()
                check(error is ValidationException && error.code == "INVALID_ORDER_KEY") {
                    "Statement-mode rolling calculation did not reject a committed duplicate: $error"
                }
                val rejected = validate(adapter, statementSuite, values).results.single()
                check(rejected.code == "INVALID_ORDER_KEY" && rejected.executionIds.size == 1) { "$rejected" }
                writer.connection.use { connection ->
                    connection.autoCommit = false
                    connection.createStatement().use { it.executeUpdate("DELETE FROM rolling_key_guard WHERE amount=101") }
                    val pendingDelete = validate(adapter, statementSuite, values).results.single()
                    check(pendingDelete.code == "INVALID_ORDER_KEY" && pendingDelete.executionIds.size == 1) { "$pendingDelete" }
                    connection.commit()
                }
                val next = context.compile(provider.plan(guardRule, statementRequest))
                val outcome = context.start(next, budget).use { provider.evaluate(guardRule, it.awaitOutcome(budget)) }
                check(outcome.violations == 0L && outcome.evaluatedCount == 1L)
            }
        }

        val pinnedRequest = request.copy(suite = guard.copy(consistency = ConsistencyMode.SNAPSHOT))
        adapter.open(pinnedRequest).use { context ->
            fun evaluate(): RuleOutcome {
                val compiled = context.compile(provider.plan(guardRule, pinnedRequest))
                return context.start(compiled, budget).use { provider.evaluate(guardRule, it.awaitOutcome(budget)) }
            }
            val before = evaluate()
            check(before.violations == 0L && before.evaluatedCount == 1L) { "$before" }
            writer.connection.use { connection ->
                connection.autoCommit = false
                connection.createStatement().use {
                    it.executeUpdate("DELETE FROM rolling_key_guard WHERE observed_at = '2025-01-01 02:00:00'")
                    it.executeUpdate("INSERT INTO rolling_key_guard VALUES ('A','2025-01-01 02:30:00',25)")
                }
                connection.commit()
            }
            val latest = validate(adapter, guard, values)
            expect(latest, mapOf("guard" to Expected(ValidationStatus.FAIL, 1)))
            check(latest.results.single().evaluatedCount == 1L) { "$latest" }
            val after = evaluate()
            check(after == before) { "Rolling result changed within a pinned snapshot: before=$before after=$after" }
        }
        verifyAnomalyContracts(adapter, writer, schema, mysql)
    }

    fun verifyRuleMatrix(adapter: DataPlatformAdapter, writer: DataSource, schema: String, mysql: Boolean) {
        val engine = if (mysql) " ENGINE=InnoDB" else ""
        val timeType = if (mysql) "DATETIME(6)" else "TIMESTAMP(6)"
        writer.connection.use { connection ->
            connection.createStatement().use {
                for (name in listOf("quality_empty", "quality_good")) {
                    it.executeUpdate("CREATE TABLE $name (id BIGINT, series_id VARCHAR(32), observed_at $timeType," +
                        "amount DECIMAL(20,4), category VARCHAR(64), low_amount DECIMAL(20,4), high_amount DECIMAL(20,4))$engine")
                }
                it.executeUpdate("INSERT INTO quality_good SELECT * FROM measurements WHERE id IN (1,3)")
            }
        }
        val rules = listOf(
            spec("row-count", "row_count_between", "min" to 1),
            spec("group-count", "grouped_row_count_between", "groupBy" to listOf("series_id"), "min" to 1),
            spec("not-null", "not_null", "column" to "amount"),
            spec("null-ratio", "null_ratio_between", "column" to "amount", "max" to 0),
            spec("range", "values_between", "column" to "amount", "min" to 0, "max" to 20),
            spec("set", "values_in_set", "column" to "category", "values" to listOf("ABC", "É")),
            spec("pair", "column_pair_comparison", "left" to "low_amount", "right" to "high_amount", "op" to "le"),
            spec("unique", "unique", "column" to "id"),
            spec("compound", "compound_unique", "columns" to listOf("series_id", "id")),
            spec("sum", "aggregate_between", "aggregate" to "sum", "column" to "amount", "min" to 0),
            spec("mean", "aggregate_between", "aggregate" to "avg", "column" to "amount", "min" to 0),
            spec("count", "aggregate_between", "aggregate" to "count", "min" to 0),
            spec("exists", "column_exists", "column" to "amount"),
            spec("columns", "required_columns", "columns" to listOf("series_id", "id")),
            spec("freshness", "freshness", "column" to "observed_at", "maxAge" to "PT2H"),
        )
        val suite = SuiteSpec("quality-matrix", "fixture", DatasetRef.Relation(RelationRef("quality_good", schema)), rules)
        expect(validate(adapter, suite), rules.associate { it.id to Expected(ValidationStatus.PASS, 0) })
        expect(validate(adapter, suite.copy(dataset = DatasetRef.Relation(RelationRef("quality_empty", schema)))),
            rules.associate { rule ->
                rule.id to when (rule.id) {
                    "row-count", "freshness" -> Expected(ValidationStatus.FAIL, 1)
                    "count", "exists", "columns" -> Expected(ValidationStatus.PASS, 0)
                    else -> Expected(ValidationStatus.SKIPPED, 0)
                }
            })
        val bucket = SuiteSpec("empty-buckets", "fixture", DatasetRef.Relation(RelationRef("quality_empty", schema)),
            listOf(spec("coverage", "required_time_buckets", "timestampColumn" to "observed_at", "bucket" to "hour")),
            ScopeSpec("observed_at", "from", "until"), mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT))
        expect(validate(adapter, bucket, mapOf("from" to time(0), "until" to time(2))),
            mapOf("coverage" to Expected(ValidationStatus.FAIL, 2)))
        verifyRowAndAggregateContracts(adapter, writer, schema, mysql)
    }

    fun verifyRelationBoundary(adapter: DataPlatformAdapter, schema: String, mysql: Boolean) {
        val count = spec("count", "row_count_between", "min" to 5, "max" to 5)
        val suite = SuiteSpec("view", "fixture", DatasetRef.Relation(RelationRef("measurement_view", schema)), listOf(count))
        check(validate(adapter, suite).status == ValidationStatus.ERROR) { "Snapshot must reject views" }
        expect(validate(adapter, suite.copy(consistency = ConsistencyMode.STATEMENT)),
            mapOf("count" to Expected(ValidationStatus.PASS, 0)))
        if (mysql) {
            check(validate(adapter, suite.copy(dataset = DatasetRef.Relation(RelationRef("legacy_rows", schema)))).status == ValidationStatus.ERROR) {
                "Snapshot must reject non-InnoDB tables"
            }
        }
        check(validate(adapter, suite.copy(dataset = DatasetRef.Relation(RelationRef("no_such_table", schema)))).status == ValidationStatus.ERROR)
    }

    internal fun expect(report: ValidationReport, expected: Map<String, Expected>) {
        check(report.results.map { it.id }.toSet() == expected.keys) {
            "Unexpected result identifiers: ${report.results.map { it.id }}, report: $report"
        }
        for (result in report.results) {
            val wanted = expected.getValue(result.id)
            check(result.status == wanted.status) {
                "Rule ${result.id} expected ${wanted.status} but got ${result.status}: $result"
            }
            wanted.violations?.let {
                check(result.violations == it) {
                    "Rule ${result.id} expected $it violations but got ${result.violations}: $result"
                }
            }
        }
    }
}
