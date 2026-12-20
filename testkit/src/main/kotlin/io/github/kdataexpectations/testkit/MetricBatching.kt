package io.github.kdataexpectations.testkit

import io.github.kdataexpectations.core.*
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.Calendar
import java.util.TimeZone
import javax.sql.DataSource
import kotlin.math.ceil

object MetricBatching {
    fun verify(adapter: DataPlatformAdapter, writer: DataSource, schema: String) {
        val rules = listOf(
            Conformance.spec("rows", "row_count_between", "min" to 4, "max" to 4),
            Conformance.spec("nonnull", "not_null", "column" to "amount").copy(severity = Severity.WARNING),
            Conformance.spec("null-tolerance", "not_null", "column" to "amount")
                .copy(maxFailureRatio = BigDecimal("0.25")),
            Conformance.spec("null-ratio", "null_ratio_between", "column" to "amount", "max" to BigDecimal("0.25")),
            aggregate("count", "count", 3, 3),
            aggregate("min", "min", 10, 10),
            aggregate("max", "max", 31, 32),
            aggregate("sum", "sum", 60, 60),
            aggregate("avg", "avg", 20, 20),
        )
        val relation = DatasetRef.Relation(RelationRef("measurements", schema))
        val suite = SuiteSpec("metric-batch", "fixture", relation, rules,
            ScopeSpec("observed_at", "from", "until"),
            mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT))
        val populated = bounds(Conformance.baseInstant, 3 * 3600L)
        val enabled = MeasuredAdapter(adapter, batching = true)
        val separate = MeasuredAdapter(adapter, batching = false)
        val report = compare(enabled, separate, suite, populated, 1, rules.size)
        check(report.results.map { it.status } == listOf(
            ValidationStatus.PASS, ValidationStatus.WARN, ValidationStatus.PASS, ValidationStatus.PASS,
            ValidationStatus.PASS, ValidationStatus.PASS, ValidationStatus.FAIL, ValidationStatus.PASS, ValidationStatus.PASS,
        )) { report.results }
        check(report.results.mapNotNull { it.executionId }.distinct().size == 1) { "Missing shared execution ID" }
        check(enabled.rows == 1 && separate.rows == rules.size)

        val strictRatio = rules[3].copy(options = mapOf("column" to "amount", "min" to BigDecimal("0.26")))
        val strictReport = compare(enabled, separate, suite.copy(rules = listOf(rules[0], strictRatio)), populated, 1, 2)
        check(strictReport.results.last().status == ValidationStatus.FAIL) { strictReport.results }

        val avg = BigDecimal("14.75")
        val fractional = suite.copy(rules = listOf(
            Conformance.spec("rows", "row_count_between", "min" to 5, "max" to 5),
            aggregate("avg", "avg", avg, avg),
        ))
        val fractionalReport = compare(enabled, separate, fractional, bounds(Conformance.baseInstant, 4 * 3600L), 1, 2)
        check(fractionalReport.status == ValidationStatus.PASS) { fractionalReport.results }

        val empty = bounds(Conformance.baseInstant.plusSeconds(24 * 3600), 3600)
        val emptyReport = compare(enabled, separate, suite, empty, 1, rules.size)
        check(emptyReport.results.map { it.status } == listOf(
            ValidationStatus.FAIL, ValidationStatus.SKIPPED, ValidationStatus.SKIPPED, ValidationStatus.SKIPPED,
            ValidationStatus.FAIL, ValidationStatus.SKIPPED, ValidationStatus.SKIPPED, ValidationStatus.SKIPPED, ValidationStatus.SKIPPED,
        )) { emptyReport.results }

        val sampled = rules[1].copy(sampleLimit = 1, sampleColumns = listOf("id"))
        val grouped = Conformance.spec("group", "grouped_row_count_between", "groupBy" to listOf("series_id"), "min" to 1)
        val mixed = suite.copy(rules = listOf(rules[0], rules[2], sampled, grouped, rules[4], rules[5]))
        compare(enabled, separate, mixed, populated, 4, mixed.rules.size)

        val opaque = suite.copy(
            dataset = DatasetRef.Query(adapter.descriptor.platform, "SELECT * FROM measurements WHERE id >= ?", listOf("id")),
            consistency = ConsistencyMode.STATEMENT,
            parameters = suite.parameters + ("id" to ParameterType.INTEGER),
        )
        compare(enabled, separate, opaque, populated + ("id" to 1L), rules.size, rules.size)

        val unknown = rules[1].copy(options = mapOf("column" to "absent_metric"))
        val invalid = suite.copy(rules = listOf(rules[0], unknown, rules[2]))
        val invalidReport = compare(enabled, separate, invalid, populated, 2, 2)
        check(invalidReport.results[1].code == "UNKNOWN_COLUMN") { invalidReport.results }

        val recoverable = MeasuredAdapter(adapter, batching = true, failBatch = true)
        val recovered = compare(recoverable, separate, suite, populated, 1 + rules.size, rules.size)
        check(recovered.results.all { it.executionIds.firstOrNull() == "controlled-query-error" }) { recovered.results }

        verifyPerformance(adapter, writer, schema, suite)
    }

    private fun verifyPerformance(adapter: DataPlatformAdapter, writer: DataSource, schema: String, suite: SuiteSpec) {
        val performance = suite.copy(dataset = DatasetRef.Relation(RelationRef("perf_observations", schema)))
        val parameters = bounds(Conformance.baseInstant.plusSeconds(96_400), 3600)
        val combined = MeasuredAdapter(adapter, batching = true)
        val separate = MeasuredAdapter(adapter, batching = false)
        val baselineCount = performance.rules.size
        val report = compare(combined, separate, performance, parameters, 1, baselineCount)
        check(report.results.first().targetCount == 3600L) { report.results }
        val baselinePlan = separate.queries.first()
        val batchPlan = combined.queries.single()
        val baselineRows = separate.rows
        val batchRows = combined.rows
        repeat(3) { compare(combined, separate, performance, parameters, 1, baselineCount) }
        val baselineSamples = mutableListOf<Double>()
        val batchSamples = mutableListOf<Double>()
        repeat(15) { iteration ->
            val runOrder = if (iteration % 2 == 0) listOf(separate, combined) else listOf(combined, separate)
            for (target in runOrder) {
                val start = System.nanoTime()
                val measured = Conformance.validate(target, performance, parameters)
                val elapsed = (System.nanoTime() - start) / 1_000_000.0
                check(measured.status == report.status && stable(measured) == stable(report)) { measured.results }
                val samples = if (target === combined) batchSamples else baselineSamples
                samples.add(elapsed)
            }
        }
        fun quantiles(samples: List<Double>): String {
            val sorted = samples.sorted()
            fun percentile(rank: Double): Double = sorted[ceil(rank * sorted.size).toInt() - 1]
            return "p50Millis=${percentile(0.50)}, p95Millis=${percentile(0.95)}"
        }
        println("METRIC_BATCH ${report.platformVersion}: seedRows=100000, scopeRows=3600, warmups=3, repetitions=15, timing=full validation")
        println("METRIC_BATCH standalone: validationQueries=$baselineCount, returnedRows=$baselineRows, ${quantiles(baselineSamples)}")
        println("METRIC_BATCH combined: validationQueries=1, returnedRows=$batchRows, ${quantiles(batchSamples)}")
        println("METRIC_BATCH standalone row count EXPLAIN:\n${explain(writer, baselinePlan)}")
        println("METRIC_BATCH combined EXPLAIN:\n${explain(writer, batchPlan)}")
    }

    private fun compare(
        enabled: MeasuredAdapter,
        separate: MeasuredAdapter,
        suite: SuiteSpec,
        parameters: Map<String, Any?>,
        expectedBatched: Int,
        expectedStandalone: Int,
    ): ValidationReport {
        val batch = Conformance.validate(enabled, suite, parameters)
        val baseline = Conformance.validate(separate, suite, parameters)
        check(batch.status == baseline.status && batch.executionErrorCode == baseline.executionErrorCode &&
            stable(batch) == stable(baseline)) {
            "${batch.platformVersion} batch changed rule results:\n${stable(batch)}\n${stable(baseline)}"
        }
        check(enabled.queries.size == expectedBatched && separate.queries.size == expectedStandalone) {
            "Expected $expectedBatched and $expectedStandalone validation queries, saw ${enabled.queries.size} and ${separate.queries.size}"
        }
        return batch
    }

    private fun stable(report: ValidationReport): List<RuleResult> = report.results.map {
        it.copy(durationMillis = 0, executionId = null, executionIds = emptyList())
    }

    private fun explain(writer: DataSource, query: CompiledPlan): String = writer.connection.use { connection ->
        connection.prepareStatement("EXPLAIN ${query.sql}").use { statement ->
            query.bindings.forEachIndexed { index, bound ->
                val value = bound.value
                if (value is Instant) {
                    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
                    statement.setTimestamp(index + 1, Timestamp.from(value), utc)
                } else statement.setObject(index + 1, value)
            }
            statement.executeQuery().use { rows ->
                val columns = 1..rows.metaData.columnCount
                buildList {
                    add(columns.joinToString(" | ") { rows.metaData.getColumnLabel(it) })
                    check(rows.next()) { "EXPLAIN returned no plan for ${query.shape}" }
                    do {
                        add(columns.joinToString(" | ") { rows.getString(it) ?: "NULL" })
                    } while (rows.next())
                }.joinToString("\n")
            }
        }
    }

    private fun bounds(start: Instant, seconds: Long): Map<String, Instant> =
        mapOf("from" to start, "until" to start.plusSeconds(seconds))

    private fun aggregate(id: String, function: String, min: Number, max: Number): RuleSpec =
        Conformance.spec(id, "aggregate_between", "aggregate" to function, "column" to "amount", "min" to min, "max" to max)

    private class MeasuredAdapter(
        private val delegate: DataPlatformAdapter,
        private val batching: Boolean,
        private val failBatch: Boolean = false,
    ) : DataPlatformAdapter by delegate {
        val queries = mutableListOf<CompiledPlan>()
        var rows: Int = 0
            private set

        override fun open(request: ExecutionRequest): RunContext {
            queries.clear()
            rows = 0
            val context = delegate.open(request)
            var batchQuery: CompiledPlan? = null
            val counted = object : RunContext by context {
                override fun start(query: CompiledPlan, budget: RemainingBudget): ExecutionHandle {
                    queries.add(query)
                    if (failBatch && query === batchQuery) return object : ExecutionHandle {
                        override val executionId = "controlled-query-error"
                        override fun awaitOutcome(budget: RemainingBudget): QueryResult =
                            throw ValidationException("QUERY_ERROR", "Controlled statement failure")
                        override fun requestCancel() = false
                        override fun terminalStatus() = TerminalStatus.FAILED
                        override fun close() = Unit
                    }
                    val handle = context.start(query, budget)
                    return object : ExecutionHandle by handle {
                        override fun awaitOutcome(budget: RemainingBudget): QueryResult =
                            handle.awaitOutcome(budget).also { rows += it.rows.size }
                    }
                }
            }
            if (!batching || context !is SnapshotBatchRunContext) return counted
            return object : SnapshotBatchRunContext, RunContext by counted {
                override fun compileBatch(operations: List<PlanOperation>): CompiledBatch? =
                    context.compileBatch(operations).also { batchQuery = it?.query }
            }
        }
    }
}
