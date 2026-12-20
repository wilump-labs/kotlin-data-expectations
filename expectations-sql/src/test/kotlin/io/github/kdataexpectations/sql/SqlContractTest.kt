package io.github.kdataexpectations.sql

import io.github.kdataexpectations.core.*
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqlContractTest {
    @Test
    fun nativeSqlRejectsOperationsAndHiddenQueries() {
        listOf(
            "DELETE FROM t",
            "SELECT 1; SELECT 2",
            "SELECT 1 INTO OUTFILE '/tmp/x'",
            "SELECT * FROM t FOR UPDATE",
            "SELECT /* hidden */ 1",
            "SELECT custom_function(1)",
            "SELECT @x := 1",
            "WITH x AS (DELETE FROM t) SELECT * FROM x",
            "SELECT schema.COUNT(x) FROM t",
            "SELECT \$\$'\$\$ AS a, RANDOM_UUID() AS b, \$\$'\$\$ AS c",
        ).forEach { sql ->
            assertFailsWith<ValidationException>(sql) { NativeSqlPolicy.validate(sql) }
        }
        NativeSqlPolicy.validate("WITH x AS (SELECT n FROM t WHERE name = ?) SELECT COUNT(*) FROM x")
        NativeSqlPolicy.validate("SELECT 'delete; update' FROM `select`")
    }

    @Test
    fun dialectQuotesIdentifiersWithoutInterpolation() {
        assertEquals("`a``b`", MysqlDialect.quoteIdentifier("a`b"))
        assertEquals("\"a\"\"b\"", H2Dialect.quoteIdentifier("a\"b"))
        assertFailsWith<ValidationException> { MysqlDialect.quoteIdentifier("") }
    }

    @Test
    fun builtInRuleCatalogAndRuleValidation() {
        val rules = BuiltInRules.providers().associateBy { it.type }
        assertEquals(17, rules.size)
        val provider = rules.getValue("rolling_mean_deviation")
        provider.validate(RuleSpec("price", provider.type, mapOf(
            "column" to "price", "orderBy" to listOf("date"),
            "previousRows" to 3, "thresholdPercent" to BigDecimal("20")
        )))
        assertFailsWith<ValidationException> {
            provider.validate(RuleSpec("price", provider.type, mapOf(
                "column" to "price", "orderBy" to listOf("date"),
                "previousRows" to 3, "minBaselineSamples" to 4, "thresholdPercent" to 20
            )))
        }
        assertFailsWith<ValidationException> {
            rules.getValue("row_count_between").validate(RuleSpec("v", "row_count_between", mapOf("min" to 2, "max" to 1)))
        }
    }

    @Test
    fun duplicateOrderKeyIsExecutionErrorAndSkippedHistoryIsReported() {
        val type = "rolling_mean_deviation"
        val provider = BuiltInRules.providers().single { it.type == type }
        val rule = RuleSpec("price", type, mapOf("column" to "price", "orderBy" to listOf("date"), "previousRows" to 3, "thresholdPercent" to 20))
        val bad = QueryResult(listOf(mapOf("DQ_INVALID" to 1L)), emptyList())
        assertFailsWith<ValidationException> { provider.evaluate(rule, bad) }
        val result = QueryResult(listOf(mapOf("dq_invalid" to 0L, "dq_target" to 1L, "dq_eligible" to 1L, "dq_evaluated" to 0L, "dq_skipped" to 1L, "dq_violations" to 0L, "dq_history_missing" to 1L)), emptyList())
        val outcome = provider.evaluate(rule, result)
        assertEquals(1L, outcome.skippedCount)
        assertEquals("INSUFFICIENT_HISTORY", outcome.reason)
        assertTrue(outcome.noData || outcome.evaluatedCount == 0L)
    }

    @Test
    fun allCompiledMetricQueriesBindInStatementOrder() {
        val scope = ResolvedScope("observed_at", Instant.parse("2025-01-01T00:00:00Z"), Instant.parse("2025-01-02T00:00:00Z"), ZoneId.of("UTC"))
        val examples = listOf(
            "column_exists" to mapOf("column" to "value"),
            "required_columns" to mapOf("columns" to listOf("value", "observed_at")),
            "row_count_between" to mapOf("min" to 1, "max" to 10),
            "grouped_row_count_between" to mapOf("min" to 1, "groupBy" to listOf("symbol")),
            "not_null" to mapOf("column" to "value"),
            "null_ratio_between" to mapOf("column" to "value", "max" to BigDecimal("0.1")),
            "values_between" to mapOf("column" to "value", "min" to 0, "max" to 10),
            "values_in_set" to mapOf("column" to "symbol", "values" to listOf("A", "B")),
            "column_pair_comparison" to mapOf("left" to "low", "right" to "high", "op" to "le"),
            "unique" to mapOf("column" to "symbol"),
            "compound_unique" to mapOf("columns" to listOf("symbol", "observed_at")),
            "aggregate_between" to mapOf("aggregate" to "sum", "column" to "value", "min" to 1),
            "freshness" to mapOf("column" to "observed_at", "maxAge" to "PT1H"),
            "required_time_buckets" to mapOf("timestampColumn" to "observed_at", "bucket" to "hour"),
            "rolling_mean_deviation" to mapOf("column" to "value", "partitionBy" to listOf("symbol"), "orderBy" to listOf("observed_at"), "previousRows" to 3, "thresholdPercent" to 20),
            "previous_period_change" to mapOf("aggregate" to "avg", "column" to "value", "groupBy" to listOf("symbol"), "thresholdPercent" to 20),
        )
        for (dialect in listOf(MysqlDialect, H2Dialect)) {
            for ((type, opts) in examples) {
                val rule = RuleSpec(type, type, opts)
                val plan = compile(dialect, rule, scope)
                assertEquals(plan.sql.count { it == '?' }, plan.bindings.size, type)
                assertTrue(plan.sql.contains("SELECT"), type)
            }
        }
    }

    @Test
    fun bucketBoundariesFollowDstInsteadOfAssuming24Hours() {
        val zone = ZoneId.of("America/New_York")
        val spring = ResolvedScope(
            "observed_at", Instant.parse("2025-03-09T05:00:00Z"),
            Instant.parse("2025-03-10T04:00:00Z"), zone
        )
        val autumn = ResolvedScope(
            "observed_at", Instant.parse("2025-11-02T04:00:00Z"),
            Instant.parse("2025-11-03T05:00:00Z"), zone
        )
        val rule = RuleSpec("buckets", "required_time_buckets", mapOf("timestampColumn" to "observed_at", "bucket" to "hour"))
        assertEquals(2 + 23 * 2, compile(H2Dialect, rule, spring).bindings.size)
        assertEquals(2 + 25 * 2, compile(H2Dialect, rule, autumn).bindings.size)
        assertEquals(2 + 2, compile(H2Dialect, rule.copy(options = rule.options + ("bucket" to "day")), spring).bindings.size)
    }

    @Test
    fun rollingUsesSingleStatementAndRetainsEarlierHistory() {
        val scope = ResolvedScope("observed_at", Instant.parse("2025-01-01T00:00:00Z"), Instant.parse("2025-01-02T00:00:00Z"), ZoneId.of("UTC"))
        val rule = RuleSpec("rolling", "rolling_mean_deviation", mapOf(
            "column" to "value", "orderBy" to listOf("observed_at"), "previousRows" to 3,
            "thresholdPercent" to 20
        ))
        val plan = compile(MysqlDialect, rule, scope)
        assertTrue("dq_bad_key" in plan.sql)
        assertTrue("ROWS BETWEEN 3 PRECEDING AND 1 PRECEDING" in plan.sql)
        assertTrue("FROM dq_raw" in plan.sql)
        assertTrue("dq_data" !in plan.sql)
        assertEquals(listOf(scope.toExclusive, scope.from, scope.toExclusive, BigDecimal(20)), plan.bindings.map { it.value })
    }

    @Test
    fun periodAliasesCannotCollideWithUserColumnNames() {
        val scope = ResolvedScope("dq_period", Instant.parse("2025-01-01T00:00:00Z"), Instant.parse("2025-01-02T00:00:00Z"), ZoneId.of("UTC"))
        val rule = RuleSpec("period", "previous_period_change", mapOf(
            "aggregate" to "avg", "column" to "dq_input_0", "groupBy" to listOf("dq_period"),
            "thresholdPercent" to 20
        ))
        val plan = compile(H2Dialect, rule, scope)
        assertTrue("\"dq_period\" AS dq_input_0" in plan.sql)
        assertTrue("\"dq_input_0\" AS dq_input_1" in plan.sql)
        assertEquals(plan.sql.count { it == '?' }, plan.bindings.size)
    }

    @Test
    fun samplesAreBoundedAndExactTotalsAreIndependentOfSampleCount() {
        val rule = RuleSpec("nulls", "not_null", mapOf("column" to "price"), sampleLimit = 1, sampleColumns = listOf("id"))
        val provider = BuiltInRules.providers().single { it.type == "not_null" }
        provider.validate(rule)
        val query = compile(H2Dialect, rule, null)
        assertTrue("COUNT(*) OVER ()" in query.sql)
        assertTrue("LIMIT 1" in query.sql)
        val outcome = provider.evaluate(rule, QueryResult(
            listOf(mapOf(
                "dq_target" to 10L, "dq_eligible" to 10L, "dq_violations" to 3L,
                "dq_has_sample" to 1, "dq_sample_0" to 42, "dq_no_data" to 0
            )), emptyList()
        ))
        assertEquals(3L, outcome.violations)
        assertEquals(listOf(mapOf("id" to 42L)), outcome.samples)
        val empty = provider.evaluate(rule, QueryResult(emptyList(), emptyList()))
        assertTrue(empty.noData)
        assertFailsWith<ValidationException> {
            BuiltInRules.providers().single { it.type == "row_count_between" }.validate(
                RuleSpec("count", "row_count_between", mapOf("min" to 1), sampleLimit = 1, sampleColumns = listOf("id"))
            )
        }
    }

    @Test
    fun temporalContractRejectsSubMicrosecondDurations() {
        val freshness = BuiltInRules.providers().single { it.type == "freshness" }
        assertFailsWith<ValidationException> {
            freshness.validate(RuleSpec("fresh", "freshness", mapOf("column" to "observed", "maxAge" to "PT0.000000001S")))
        }
    }

    @Test
    fun requiredBucketAndPreviousPeriodRejectInvalidSuiteBeforeExecution() {
        val rule = RuleSpec("coverage", "required_time_buckets", mapOf("timestampColumn" to "observed_at", "bucket" to "hour"))
        val provider = BuiltInRules.providers().single { it.type == rule.type }
        val suite = SuiteSpec("s", "source", DatasetRef.Relation(RelationRef("readings")), listOf(rule))
        assertFailsWith<ValidationException> { provider.validateForSuite(rule, suite) }
        assertFailsWith<ValidationException> {
            provider.validateForSuite(rule, suite.copy(scope = ScopeSpec("wrong_timestamp", "from", "until")))
        }
        provider.validateForSuite(rule, suite.copy(scope = ScopeSpec("observed_at", "from", "until")))
        val period = RuleSpec("period", "previous_period_change", mapOf("aggregate" to "count", "thresholdPercent" to 20))
        assertFailsWith<ValidationException> {
            BuiltInRules.providers().single { it.type == period.type }.validateForSuite(period, suite)
        }
    }

    @Test
    fun generatedCteNamesDoNotShadowSourceRelations() {
        val rule = RuleSpec("count", "row_count_between", mapOf("min" to 1))
        val suite = SuiteSpec("s", "source", DatasetRef.Relation(RelationRef("dq_raw")), listOf(rule))
        val request = ExecutionRequest(suite, null, emptyMap(), Instant.EPOCH, RunBudget())
        val plan = SqlCompiler(H2Dialect).compile(PlanOperation(rule, request))
        assertTrue("WITH dq1_raw AS (SELECT * FROM \"dq_raw\")" in plan.sql)
    }

    @Test
    fun timeBucketCorrelationUsesQualifiedOuterBoundaries() {
        val scope = ResolvedScope("observed_at", Instant.parse("2025-01-01T00:00:00Z"), Instant.parse("2025-01-01T02:00:00Z"), ZoneId.of("UTC"))
        val rule = RuleSpec("buckets", "required_time_buckets", mapOf("timestampColumn" to "observed_at", "bucket" to "hour"))
        val plan = compile(H2Dialect, rule, scope)
        assertTrue("dq_data.\"observed_at\" >= dq_expected.dq_start" in plan.sql)
        assertTrue("dq_data.\"observed_at\" < dq_expected.dq_end" in plan.sql)
    }

    @Test
    fun portableExactNumbersRejectApproximateBounds() {
        val rule = RuleSpec("precision", "values_between", mapOf("column" to "price", "max" to 9007199254740992.0))
        val suite = SuiteSpec("s", "source", DatasetRef.Relation(RelationRef("readings")), listOf(rule))
        val request = ExecutionRequest(suite, null, emptyMap(), Instant.EPOCH, RunBudget())
        val types = mapOf("price" to SqlColumnKind.EXACT_NUMBER)
        assertFailsWith<ValidationException> {
            SqlCompiler(MysqlDialect).compile(PlanOperation(rule, request), types)
        }
        val exact = rule.copy(options = rule.options + ("max" to BigDecimal("9007199254740992")))
        val compiled = SqlCompiler(MysqlDialect).compile(PlanOperation(exact, request), types)
        assertEquals(BigDecimal("9007199254740992"), compiled.bindings.single().value)
    }

    @Test
    fun nativeExtensionPlansRequireStatementModeAndHonorDirectAndNamedBinds() {
        val rule = RuleSpec("custom", "domain_rule")
        val suite = SuiteSpec(
            "s", "source", DatasetRef.Relation(RelationRef("readings")), listOf(rule),
            consistency = ConsistencyMode.STATEMENT
        )
        val request = ExecutionRequest(suite, null, mapOf("limit" to BoundValue(42)), Instant.EPOCH, RunBudget())
        val native = NativeQueryPlan("h2", "SELECT COUNT(*) FROM readings WHERE price > ?", listOf("limit"), "readings")
        val compiler = SqlCompiler(H2Dialect)
        val named = compiler.compile(PlanOperation(rule, request, native))
        assertTrue(named.nativeSql)
        assertEquals(listOf(BoundValue(42)), named.bindings)
        val direct = native.copy(bind = emptyList(), boundValues = listOf(BoundValue(BigDecimal("1.25"))))
        assertEquals(direct.boundValues, compiler.compile(PlanOperation(rule, request, direct)).bindings)
        assertFailsWith<ValidationException> {
            compiler.compile(PlanOperation(rule, request.copy(suite = suite.copy(consistency = ConsistencyMode.SNAPSHOT)), native))
        }
        assertFailsWith<ValidationException> {
            compiler.compile(PlanOperation(rule, request, native.copy(sql = "SELECT RANDOM_UUID() FROM readings WHERE price > ?")))
        }
    }

    private fun compile(dialect: SqlDialect, rule: RuleSpec, scope: ResolvedScope?): CompiledPlan {
        val suite = SuiteSpec("sample", "source", DatasetRef.Relation(RelationRef("readings", "metrics")), listOf(rule))
        val request = ExecutionRequest(suite, scope, emptyMap(), Instant.parse("2025-12-31T00:00:00Z"), RunBudget())
        return SqlCompiler(dialect).compile(PlanOperation(rule, request))
    }
}
