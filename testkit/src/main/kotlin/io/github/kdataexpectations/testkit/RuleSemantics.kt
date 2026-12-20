package io.github.kdataexpectations.testkit

import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.core.ValidationStatus.*
import io.github.kdataexpectations.testkit.Conformance.Expected
import io.github.kdataexpectations.testkit.Conformance.expect
import io.github.kdataexpectations.testkit.Conformance.spec
import io.github.kdataexpectations.testkit.Conformance.time
import io.github.kdataexpectations.testkit.Conformance.validate
import java.math.BigDecimal
import javax.sql.DataSource

private val timeScope = ScopeSpec("observed_at", "from", "until")
private val timeParameters = mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT)

private fun ValidationReport.rule(id: String): RuleResult = results.single { it.id == id }

private fun RuleResult.expectCounts(target: Long, eligible: Long, evaluated: Long = eligible, skipped: Long = 0) {
    check(targetCount == target && eligibleCount == eligible && evaluatedCount == evaluated && skippedCount == skipped) {
        "$id expected counts target=$target eligible=$eligible evaluated=$evaluated skipped=$skipped: $this"
    }
}

private fun RuleResult.expectNumber(name: String, expected: String) {
    val value = (observed[name] as? Number)?.toString()?.toBigDecimal()
    check(value?.compareTo(BigDecimal(expected)) == 0) { "$id expected $name=$expected: $this" }
}

fun verifyFractionalDeviations(adapter: DataPlatformAdapter, writer: DataSource, schema: String, catalog: String? = null) {
    writer.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE deviation_readings (observed_at TIMESTAMP(6), amount BIGINT, wide_amount DECIMAL(38,9))")
            statement.executeUpdate(
                """INSERT INTO deviation_readings VALUES
                    (TIMESTAMP '2025-01-01 00:00:00', 200, 1),
                    (TIMESTAMP '2025-01-01 01:00:00', 201, 1000000000000000000)
                """.trimIndent(),
            )
            statement.executeUpdate("CREATE TABLE deviation_counts (observed_at TIMESTAMP(6))")
            val rows = List(200) { "(TIMESTAMP '2025-01-01 00:00:00')" } +
                List(201) { "(TIMESTAMP '2025-01-01 01:00:00')" }
            statement.executeUpdate("INSERT INTO deviation_counts VALUES ${rows.joinToString()}")
        }
    }
    val threshold = BigDecimal("0.4")
    val rolling = spec("rolling", "rolling_mean_deviation", "column" to "amount", "orderBy" to listOf("observed_at"),
        "previousRows" to 1, "thresholdPercent" to threshold)
    val wideRolling = rolling.copy(id = "wide-rolling", options = rolling.options + ("column" to "wide_amount"))
    val period = spec("period", "previous_period_change", "aggregate" to "count", "thresholdPercent" to threshold)
    val window = mapOf("from" to time(1), "until" to time(2))
    fun report(table: String, rules: List<RuleSpec>) = validate(adapter, SuiteSpec(
        "fractional-deviation", "fixture", DatasetRef.Relation(RelationRef(table, schema, catalog)),
        rules, timeScope, timeParameters,
    ), window)

    val readings = report("deviation_readings", listOf(rolling, wideRolling))
    expect(readings, mapOf("rolling" to Expected(FAIL, 1), "wide-rolling" to Expected(FAIL, 1)))
    readings.rule("rolling").expectNumber("maxDeviationPercent", "0.5")
    readings.rule("wide-rolling").expectNumber("maxDeviationPercent", "99999999999999999900")
    val counts = report("deviation_counts", listOf(period))
    expect(counts, mapOf("period" to Expected(FAIL, 1)))
    counts.rule("period").expectNumber("maxDeviationPercent", "0.5")
}

internal fun verifyRowAndAggregateContracts(adapter: DataPlatformAdapter, writer: DataSource, schema: String, mysql: Boolean) {
    val engine = if (mysql) " ENGINE=InnoDB" else ""
    val labelType = if (mysql) "VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci" else "VARCHAR(32)"
    writer.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                "CREATE TABLE quality_boundaries (id BIGINT, label $labelType, control_label $labelType, " +
                    "amount DECIMAL(20,4), too_precise DECIMAL(38,10), too_wide DECIMAL(30,0))$engine"
            )
            statement.executeUpdate(
                """
                INSERT INTO quality_boundaries VALUES
                (1,'ABC','ABC',0,0.0000000001,100000000000000000000000000000),
                (2,'abc','ABC',10,NULL,NULL),
                (2,'ABC ','ABC',20,NULL,NULL),
                (3,'É','É',NULL,NULL,NULL),
                (4,'é','É',NULL,NULL,NULL),
                (5,'E','É',-1,NULL,NULL),
                (NULL,NULL,'ABC',20,NULL,NULL),
                (NULL,NULL,NULL,20,NULL,NULL)
                """.trimIndent()
            )
        }
    }
    val notNull = spec("not-null", "not_null", "column" to "amount")
    val range = spec("range", "values_between", "column" to "amount", "min" to 0, "max" to 20)
    val set = spec("set", "values_in_set", "column" to "label", "values" to listOf("ABC", "É"))
    val pair = spec("pair", "column_pair_comparison", "left" to "label", "right" to "control_label", "op" to "eq")
    val unique = spec("unique", "unique", "column" to "id")
    val compound = spec("compound", "compound_unique", "columns" to listOf("id", "label"))
    val average = spec("average", "aggregate_between", "aggregate" to "avg", "column" to "amount", "min" to BigDecimal("11.5"),
        "max" to BigDecimal("11.5"))
    val rules = listOf(
        spec("row-over", "row_count_between", "max" to 7),
        spec("null-group", "grouped_row_count_between", "groupBy" to listOf("label"), "min" to 1, "max" to 1),
        notNull.copy(id = "tolerated", maxFailures = 2, maxFailureRatio = BigDecimal("0.25")),
        notNull.copy(id = "ratio-over", maxFailures = 2, maxFailureRatio = BigDecimal("0.249999999"), severity = Severity.WARNING),
        notNull.copy(id = "count-over", maxFailures = 1, maxFailureRatio = BigDecimal("0.25")),
        spec("ratio", "null_ratio_between", "column" to "amount", "min" to BigDecimal("0.25"), "max" to BigDecimal("0.25")),
        spec("ratio-too-high", "null_ratio_between", "column" to "amount", "max" to BigDecimal("0.249999999")),
        range,
        range.copy(id = "exclusive", options = range.options + mapOf("lowerInclusive" to false, "upperInclusive" to false)),
        range.copy(id = "range-null-fails", nullPolicy = NullPolicy.FAIL),
        spec("text-range", "values_between", "column" to "label", "min" to "ABC", "max" to "ABC ", "lowerInclusive" to false),
        set,
        set.copy(id = "set-null-fails", nullPolicy = NullPolicy.FAIL),
        pair,
        pair.copy(id = "pair-null-fails", nullPolicy = NullPolicy.FAIL),
        unique,
        unique.copy(id = "unique-null-fails", nullPolicy = NullPolicy.FAIL),
        compound,
        compound.copy(id = "compound-null-fails", nullPolicy = NullPolicy.FAIL),
        spec("count", "aggregate_between", "aggregate" to "count", "column" to "amount", "min" to 6, "max" to 6),
        spec("min", "aggregate_between", "aggregate" to "min", "column" to "label", "min" to "ABC", "max" to "ABC"),
        spec("max", "aggregate_between", "aggregate" to "max", "column" to "label", "min" to "é", "max" to "é"),
        spec("sum", "aggregate_between", "aggregate" to "sum", "column" to "amount", "max" to BigDecimal("68.999999999")),
        average,
        average.copy(id = "average-over", options = average.options - "min" + ("max" to BigDecimal("11.499999999"))),
        spec("grouped-aggregate", "aggregate_between", "aggregate" to "sum", "column" to "amount",
            "groupBy" to listOf("label"), "max" to 20),
        spec("type", "values_between", "column" to "amount", "max" to "20"),
        spec("precision", "values_between", "column" to "too_precise", "min" to 0),
        spec("width", "values_between", "column" to "too_wide", "min" to 0)
    )
    val suite = SuiteSpec("quality-boundaries", "fixture", DatasetRef.Relation(RelationRef("quality_boundaries", schema)), rules)
    val report = validate(adapter, suite)
    expect(report, mapOf(
        "row-over" to Expected(FAIL, 1), "null-group" to Expected(FAIL, 1),
        "tolerated" to Expected(PASS, 2), "ratio-over" to Expected(WARN, 2), "count-over" to Expected(FAIL, 2),
        "ratio" to Expected(PASS, 0), "ratio-too-high" to Expected(FAIL, 1),
        "range" to Expected(FAIL, 1), "exclusive" to Expected(FAIL, 5), "range-null-fails" to Expected(FAIL, 3),
        "text-range" to Expected(FAIL, 5), "set" to Expected(FAIL, 4), "set-null-fails" to Expected(FAIL, 6),
        "pair" to Expected(FAIL, 4), "pair-null-fails" to Expected(FAIL, 6), "unique" to Expected(FAIL, 2),
        "unique-null-fails" to Expected(FAIL, 4), "compound" to Expected(PASS, 0), "compound-null-fails" to Expected(FAIL, 2),
        "count" to Expected(PASS, 0), "min" to Expected(PASS, 0), "max" to Expected(PASS, 0), "sum" to Expected(FAIL, 1),
        "average" to Expected(PASS, 0), "average-over" to Expected(FAIL, 1), "grouped-aggregate" to Expected(FAIL, 1),
        "type" to Expected(ERROR), "precision" to Expected(ERROR), "width" to Expected(ERROR)
    ))
    check(report.rule("null-group").targetCount == 7L)
    report.rule("tolerated").expectCounts(8, 8)
    report.rule("ratio").expectNumber("nullCount", "2")
    report.rule("ratio").expectNumber("value", "0.25")
    for (id in listOf("range", "set", "pair", "unique", "compound")) report.rule(id).expectCounts(8, 6)
    for (id in listOf("range-null-fails", "set-null-fails", "pair-null-fails", "unique-null-fails", "compound-null-fails")) {
        report.rule(id).expectCounts(8, 8)
    }
    report.rule("unique-null-fails").expectNumber("duplicateRows", "2")
    report.rule("unique-null-fails").expectNumber("duplicateGroups", "1")
    report.rule("unique-null-fails").expectNumber("excessRows", "1")
    check(report.rule("min").observed["value"] == "ABC" && report.rule("max").observed["value"] == "é")
    report.rule("sum").expectNumber("value", "69")
    report.rule("average").expectNumber("value", "11.5")
    val grouped = report.rule("grouped-aggregate")
    check(grouped.targetCount == 7L && grouped.evaluatedCount == 5L && grouped.skippedCount == 2L) { "$grouped" }
    check(listOf("type", "precision", "width").all { report.rule(it).code == "UNSUPPORTED_CAPABILITY" })
    check(report.results.all { it.samples.isEmpty() })
    check(report.runId.isNotBlank() && report.configHash == "fixture" && report.suiteId == suite.id)
    if (mysql) {
        val nativeComparison = suite.copy(rules = listOf(set, pair).map { rule ->
            rule.copy(options = rule.options + ("semantics" to "native"))
        })
        expect(validate(adapter, nativeComparison), mapOf("set" to Expected(PASS, 0), "pair" to Expected(PASS, 0)))
    }

    val zeroDenominator = range.copy(maxFailureRatio = BigDecimal.ONE)
    val zeroDenominatorRules = listOf(
        zeroDenominator,
        zeroDenominator.copy(id = "required-range", noDataPolicy = NoDataPolicy.FAIL),
        range.copy(id = "null-range", nullPolicy = NullPolicy.FAIL),
        range.copy(id = "sampled-range", nullPolicy = NullPolicy.FAIL, sampleLimit = 1, sampleColumns = listOf("id")),
        spec("all-null", "null_ratio_between", "column" to "amount", "min" to 1, "max" to 1)
    )
    // The emitted SELECT runs against the same real fixture, isolating the two NULL rows.
    val allNull = suite.copy(
        dataset = DatasetRef.Query(adapter.descriptor.platform, "SELECT id, amount FROM quality_boundaries WHERE amount IS NULL"),
        rules = zeroDenominatorRules,
        consistency = ConsistencyMode.STATEMENT
    )
    val allNullReport = validate(adapter, allNull)
    expect(allNullReport, mapOf("range" to Expected(SKIPPED, 0), "required-range" to Expected(FAIL, 0),
        "null-range" to Expected(FAIL, 2), "sampled-range" to Expected(FAIL, 2), "all-null" to Expected(PASS, 0)))
    allNullReport.rule("range").expectCounts(2, 0)
    check(allNullReport.rule("range").reason == "NO_DATA")
    val sample = allNullReport.rule("sampled-range")
    sample.expectCounts(2, 2)
    check(sample.samples.single().keys == setOf("id") && (sample.samples.single().getValue("id") as Number).toLong() in setOf(3L, 4L))
    allNullReport.rule("all-null").expectNumber("value", "1")

    val minNullRatio = spec("zero-null-ratio", "null_ratio_between", "column" to "amount", "min" to BigDecimal("0.4"))
    val noNulls = allNull.copy(
        dataset = DatasetRef.Query(adapter.descriptor.platform, "SELECT amount FROM quality_boundaries WHERE id = 2"),
        rules = listOf(minNullRatio)
    )
    val noNullsReport = validate(adapter, noNulls)
    expect(noNullsReport, mapOf("zero-null-ratio" to Expected(FAIL, 1)))
    noNullsReport.rule("zero-null-ratio").expectNumber("value", "0")

    // MySQL limits decimal arithmetic precision; H2 enforces the precision of an explicit cast.
    val overflowing = if (mysql) "too_wide * too_wide * too_wide" else "CAST(too_wide AS DECIMAL(29,0))"
    val overflow = spec("overflow", "unexpected_rows", "platform" to adapter.descriptor.platform,
        "effectiveTarget" to "quality_boundaries", "sql" to "SELECT id FROM quality_boundaries WHERE $overflowing > 0")
    val next = spec("next", "row_count_between", "min" to 8, "max" to 8)
    val overflowReport = validate(adapter, suite.copy(rules = listOf(overflow, next), consistency = ConsistencyMode.STATEMENT))
    expect(overflowReport, mapOf("overflow" to Expected(ERROR), "next" to Expected(PASS, 0)))
    check(overflowReport.rule("overflow").code == "QUERY_ERROR" && overflowReport.executionErrorCode == null)
}

internal fun verifyDatasetContracts(adapter: DataPlatformAdapter, schema: String, platform: String, catalog: String? = null) {
    val table = DatasetRef.Relation(RelationRef("measurements", schema, catalog))
    val count = spec("count", "row_count_between", "min" to 3, "max" to 3)
    val notNull = spec("nonnull", "not_null", "column" to "amount")
    val suite = SuiteSpec("target-equivalence", "fixture", table, listOf(count, notNull), timeScope, timeParameters,
        consistency = ConsistencyMode.STATEMENT)
    val window = mapOf("from" to time(1), "until" to time(3))
    val expected = mapOf("count" to Expected(PASS, 0), "nonnull" to Expected(FAIL, 1))
    expect(validate(adapter, suite, window), expected)
    expect(validate(adapter, suite.copy(dataset = DatasetRef.Relation(RelationRef("measurement_view", schema, catalog))), window), expected)
    val query = DatasetRef.Query(platform, "SELECT * FROM measurements WHERE id >= ?", listOf("lower_id"))
    val bound = suite.copy(dataset = query, parameters = timeParameters + ("lower_id" to ParameterType.INTEGER))
    val bindings = window + ("lower_id" to 2L)
    val boundReport = validate(adapter, bound, bindings)
    expect(boundReport, expected)
    check(boundReport.scope?.from == time(1) && boundReport.scope?.toExclusive == time(3))
    check(boundReport.consistency?.mode == ConsistencyMode.STATEMENT && boundReport.rule("count").scopeApplication == "AUTO")
    val custom = spec("custom", "unexpected_rows", "platform" to platform, "effectiveTarget" to "measurements",
        "scopeApplication" to "custom", "sql" to "SELECT id FROM measurements WHERE amount > ?", "bind" to listOf("limit"))
        .copy(sampleLimit = 1, sampleColumns = listOf("id"))
    val native = suite.copy(rules = listOf(custom), parameters = timeParameters + ("limit" to ParameterType.INTEGER))
    val customReport = validate(adapter, native, window + ("limit" to 0L))
    expect(customReport, mapOf("custom" to Expected(FAIL, 3)))
    val result = customReport.rule("custom")
    check(result.scopeApplication == "CUSTOM" && result.effectiveTarget == "measurements")
    check(result.samples.single().keys == setOf("id"))
    val empty = validate(adapter, native, window + ("limit" to 30L))
    expect(empty, mapOf("custom" to Expected(PASS, 0)))
    check(empty.rule("custom").samples.isEmpty())

    val errors = suite.copy(rules = listOf(
        spec("columns", "column_exists", "column" to "unknown_column"),
        spec("measurements", "not_null", "column" to "unknown_column"),
        count
    ))
    val ruleErrors = validate(adapter, errors, window)
    expect(ruleErrors, mapOf("columns" to Expected(FAIL, 1), "measurements" to Expected(ERROR), "count" to Expected(PASS, 0)))
    check(ruleErrors.rule("columns").observed["missingColumns"] == listOf("unknown_column"))
    check(ruleErrors.rule("measurements").code == "UNKNOWN_COLUMN" && ruleErrors.executionErrorCode == null)

    val unavailable = suite.copy(dataset = DatasetRef.Relation(RelationRef("measurements", "unknown_schema", catalog)))
    val unavailableReport = validate(adapter, unavailable, window)
    check(unavailableReport.status == ERROR && unavailableReport.executionErrorCode == "QUERY_ERROR") { "$unavailableReport" }
    val invalid = bound.copy(dataset = query.copy(sql = "SELECT * FROM measurements WHERE id >= ? AND"))
    val invalidReport = validate(adapter, invalid, bindings)
    check(invalidReport.status == ERROR && invalidReport.executionErrorCode == "QUERY_ERROR") { "$invalidReport" }
    val brokenRule = custom.copy(options = custom.options + ("sql" to "SELECT unknown_column AS id FROM measurements WHERE amount > ?"))
    val brokenReport = validate(adapter, native.copy(rules = listOf(brokenRule, count)), window + ("limit" to 0L))
    expect(brokenReport, mapOf("custom" to Expected(ERROR), "count" to Expected(PASS, 0)))
    check(brokenReport.rule("custom").code == "QUERY_ERROR" && brokenReport.executionErrorCode == null)
}

internal fun verifyAnomalyContracts(adapter: DataPlatformAdapter, writer: DataSource, schema: String, mysql: Boolean) {
    val engine = if (mysql) " ENGINE=InnoDB" else ""
    val instantType = if (mysql) "DATETIME(6)" else "TIMESTAMP(6)"
    writer.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                "CREATE TABLE ordered_edges (series_id VARCHAR(16), observed_at $instantType, seq BIGINT, amount INT)$engine"
            )
            statement.executeUpdate(
                """
                INSERT INTO ordered_edges VALUES
                ('a','2025-01-01 01:00:00',1,100), ('a','2025-01-01 02:00:00',1,NULL),
                ('a','2025-01-01 03:00:00',1,120), ('a','2025-01-01 03:00:00',2,NULL),
                ('a','2025-01-01 04:00:00',NULL,999)
                """.trimIndent()
            )
            statement.executeUpdate(
                "CREATE TABLE exact_periods (series_id VARCHAR(16), observed_at $instantType, amount DECIMAL(20,4))$engine"
            )
            statement.executeUpdate(
                """
                INSERT INTO exact_periods VALUES
                (NULL,'2025-01-01 02:00:00',-100), (NULL,'2025-01-01 02:15:00',-100), (NULL,'2025-01-01 03:00:00',-80),
                ('repeat','2025-01-01 02:00:00',1), ('repeat','2025-01-01 02:15:00',1),
                ('repeat','2025-01-01 02:30:00',2), ('repeat','2025-01-01 03:00:00',2),
                ('missing','2025-01-01 02:00:00',NULL), ('missing','2025-01-01 03:00:00',10),
                ('repeat','2025-01-01 01:59:59.999999',999), ('repeat','2025-01-01 04:00:00',999)
                """.trimIndent()
            )
            statement.executeUpdate("CREATE TABLE fresh_edges (observed_at $instantType)$engine")
            statement.executeUpdate(
                "INSERT INTO fresh_edges VALUES ('2025-01-01 03:00:00'), ('2025-01-01 04:30:00'), (NULL)"
            )
        }
    }

    val rolling = spec("rolling", "rolling_mean_deviation", "column" to "amount", "partitionBy" to listOf("series_id"),
        "orderBy" to listOf("observed_at", "seq"), "previousRows" to 2, "minBaselineSamples" to 1, "thresholdPercent" to 20)
    val rollSuite = SuiteSpec("rolling-boundaries", "fixture", DatasetRef.Relation(RelationRef("ordered_edges", schema)), listOf(
        rolling,
        rolling.copy(id = "just-over-threshold", options = rolling.options + ("thresholdPercent" to BigDecimal("20.000000001"))),
        rolling.copy(id = "with-tolerance", maxFailures = 1),
        rolling.copy(id = "null-observation", nullPolicy = NullPolicy.FAIL),
        rolling.copy(id = "short-history", options = rolling.options + ("minBaselineSamples" to 2)),
        rolling.copy(id = "duplicate-order", options = rolling.options + ("orderBy" to listOf("observed_at")))
    ), timeScope, timeParameters)
    val window = mapOf("from" to time(3), "until" to time(4))
    for (mode in ConsistencyMode.entries) {
        val rollingReport = validate(adapter, rollSuite.copy(consistency = mode), window)
        expect(rollingReport, mapOf("rolling" to Expected(FAIL, 1), "just-over-threshold" to Expected(PASS, 0), "with-tolerance" to Expected(PASS, 1),
            "null-observation" to Expected(FAIL, 2), "short-history" to Expected(SKIPPED, 0), "duplicate-order" to Expected(ERROR)))
        rollingReport.rule("rolling").expectCounts(2, 1)
        rollingReport.rule("null-observation").expectCounts(2, 2)
        rollingReport.rule("short-history").expectCounts(2, 1, evaluated = 0, skipped = 1)
        check(rollingReport.rule("short-history").reason == "INSUFFICIENT_HISTORY")
        check(rollingReport.rule("duplicate-order").code == "INVALID_ORDER_KEY")
        val nullKey = validate(adapter, rollSuite.copy(rules = listOf(rolling), consistency = mode),
            mapOf("from" to time(4), "until" to time(5)))
        expect(nullKey, mapOf("rolling" to Expected(ERROR)))
        check(nullKey.rule("rolling").code == "INVALID_ORDER_KEY")
    }

    val avg = spec("period", "previous_period_change", "aggregate" to "avg", "column" to "amount",
        "groupBy" to listOf("series_id"), "thresholdPercent" to 20)
    val count = avg.copy(id = "observed-zero", options = avg.options + ("aggregate" to "count"))
    val absolute = count.copy(id = "absolute-at-boundary", options = count.options + mapOf(
        "thresholdPercent" to 100, "zeroBaselinePolicy" to "absolute", "absoluteTolerance" to 1
    ))
    val periodSuite = SuiteSpec("period-boundaries", "fixture", DatasetRef.Relation(RelationRef("exact_periods", schema)),
        listOf(avg, avg.copy(id = "exact-repeat", options = avg.options + ("thresholdPercent" to 50)),
            avg.copy(id = "over-repeat", options = avg.options + ("thresholdPercent" to BigDecimal("50.000000001"))), count,
            count.copy(id = "count-over-threshold", options = count.options + ("thresholdPercent" to BigDecimal("50.000000001"))),
            absolute, absolute.copy(id = "absolute-below-boundary", options = absolute.options +
                ("absoluteTolerance" to BigDecimal("1.000000001")))),
        timeScope, timeParameters)
    val periodReport = validate(adapter, periodSuite, window)
    expect(periodReport, mapOf("period" to Expected(FAIL, 2), "exact-repeat" to Expected(FAIL, 1),
        "over-repeat" to Expected(SKIPPED, 0), "observed-zero" to Expected(FAIL, 2), "count-over-threshold" to Expected(FAIL, 1),
        "absolute-at-boundary" to Expected(FAIL, 1), "absolute-below-boundary" to Expected(PASS, 0)))
    periodReport.rule("period").expectCounts(3, 3, evaluated = 2, skipped = 1)
    periodReport.rule("observed-zero").expectNumber("undefinedBaselineCount", "1")
    periodReport.rule("observed-zero").expectNumber("insufficientHistoryCount", "0")
    val emptyRules = listOf(avg, avg.copy(id = "required-period", noDataPolicy = NoDataPolicy.FAIL), count)
    val emptyPeriod = validate(adapter, periodSuite.copy(rules = emptyRules), mapOf("from" to time(0), "until" to time(1)))
    expect(emptyPeriod, mapOf("period" to Expected(SKIPPED, 0), "required-period" to Expected(FAIL, 0),
        "observed-zero" to Expected(SKIPPED, 0)))
    emptyPeriod.rule("period").expectCounts(0, 0)
    check(emptyPeriod.rule("period").reason == "NO_DATA")
    val openPeriod = validate(adapter, periodSuite.copy(rules = listOf(avg)), mapOf("from" to time(3), "until" to time(5)))
    expect(openPeriod, mapOf("period" to Expected(ERROR)))
    check(openPeriod.rule("period").code == "INVALID_SCOPE")

    val freshness = spec("fresh", "freshness", "column" to "observed_at", "maxAge" to "PT1H", "futureTolerance" to "PT30M")
    val freshSuite = SuiteSpec("freshness-boundaries", "fixture", DatasetRef.Relation(RelationRef("fresh_edges", schema)), listOf(
        freshness,
        freshness.copy(id = "past-cutoff", options = freshness.options + ("maxAge" to "PT59M59.999999S")),
        freshness.copy(id = "beyond-future", options = freshness.options + ("futureTolerance" to "PT29M59.999999S"))
    ))
    val freshReport = validate(adapter, freshSuite)
    expect(freshReport, mapOf("fresh" to Expected(PASS, 0), "past-cutoff" to Expected(FAIL, 1), "beyond-future" to Expected(FAIL, 1)))
    freshReport.rule("fresh").expectNumber("futureCount", "0")
    freshReport.rule("beyond-future").expectNumber("futureCount", "1")
    val futureOnly = freshSuite.copy(
        dataset = DatasetRef.Query(adapter.descriptor.platform, "SELECT observed_at FROM fresh_edges WHERE observed_at >= ?", listOf("after")),
        rules = listOf(freshness), parameters = mapOf("after" to ParameterType.INSTANT), consistency = ConsistencyMode.STATEMENT
    )
    val futureOnlyReport = validate(adapter, futureOnly, mapOf("after" to time(4)))
    expect(futureOnlyReport, mapOf("fresh" to Expected(FAIL, 1)))
    check(futureOnlyReport.rule("fresh").observed.containsKey("latest") && futureOnlyReport.rule("fresh").observed["latest"] == null)
    futureOnlyReport.rule("fresh").expectNumber("futureCount", "0")
}
