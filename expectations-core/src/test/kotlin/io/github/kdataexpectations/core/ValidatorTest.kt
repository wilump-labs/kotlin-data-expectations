package io.github.kdataexpectations.core

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import kotlin.test.*

class ValidatorTest {
    private val provider = object : RuleProvider {
        override val type = "fake"
        override fun validate(rule: RuleSpec) = Unit
        override fun evaluate(rule: RuleSpec, result: QueryResult): RuleOutcome {
            val row = result.rows.single()
            return RuleOutcome(violations = (row.getValue("violations") as Long),
                eligibleCount = 10, evaluatedCount = 10, skippedCount = (row.getValue("skipped") as Long))
        }
    }

    @Test
    fun `non JDBC adapter supports statuses and resource closure`() {
        val adapter = FakeAdapter()
        val rules = listOf(
            RuleSpec("pass", "fake", mapOf("violations" to 1L), maxFailures = 1),
            RuleSpec("warning", "fake", mapOf("violations" to 2L), severity = Severity.WARNING),
            RuleSpec("partial", "fake", mapOf("skipped" to 2L)),
            RuleSpec("fail", "fake", mapOf("violations" to 2L), nullPolicy = NullPolicy.FAIL,
                maxFailureRatio = BigDecimal("0.1")),
            RuleSpec("no-data", "fake", mapOf("skipped" to 1L), noDataPolicy = NoDataPolicy.FAIL),
        )
        val report = validator(adapter, rules).validate(ValidationRequest("suite", runId = "status-contract"))
        assertEquals(listOf(ValidationStatus.PASS, ValidationStatus.WARN, ValidationStatus.SKIPPED,
            ValidationStatus.FAIL, ValidationStatus.FAIL), report.results.map { it.status })
        assertEquals("status-contract", report.runId)
        assertEquals("suite", report.suiteId)
        assertEquals("hash", report.configHash)
        assertEquals(1L, report.results[0].expected["maxFailures"])
        assertEquals(0L, report.results[1].expected["maxFailures"])
        assertEquals("skip", report.results[2].expected["noDataPolicy"])
        assertEquals("fail", report.results[3].expected["nullPolicy"])
        assertEquals(BigDecimal("0.1"), report.results[3].expected["maxFailureRatio"])
        assertFalse("maxFailures" in report.results[3].expected)
        assertEquals("fail", report.results[4].expected["noDataPolicy"])
        assertTrue(report.results.all { !it.reason.isNullOrBlank() })
        assertEquals(ValidationStatus.FAIL, report.status)
        assertEquals(5, adapter.handlesClosed)
        assertTrue(adapter.closed)
        assertFailsWith<ValidationFailedException> { report.requireSuccessful() }
        val warningAndSkipped = report.copy(results = report.results.take(3))
        assertSame(warningAndSkipped, warningAndSkipped.requireSuccessful(allowWarnings = true, allowSkipped = true))
        assertFailsWith<ValidationFailedException> { warningAndSkipped.requireSuccessful(allowSkipped = false) }
        assertFailsWith<ValidationFailedException> { warningAndSkipped.requireSuccessful(allowWarnings = false, allowSkipped = true) }
    }

    @Test
    fun `runtime binding failure is reported without opening adapter`() {
        val adapter = FakeAdapter()
        val suite = SuiteSpec("suite", "fake", DatasetRef.Relation(RelationRef("t")),
            listOf(RuleSpec("r", "fake", emptyMap())), parameters = mapOf("start" to ParameterType.INSTANT))
        val report = Validator(DataSourceRegistry.of("fake" to adapter), RuleRegistry.of(listOf(provider)),
            StaticConfigSource(ConfigSnapshot(listOf(suite), "hash"))).validate(ValidationRequest("suite"))
        assertEquals(ValidationStatus.ERROR, report.status)
        assertFalse(adapter.opened)
        assertEquals("hash", report.configHash)
    }

    @Test
    fun `scope resolves typed parameters and invalid ordering errors before execution`() {
        val adapter = FakeAdapter()
        val suite = SuiteSpec("suite", "fake", DatasetRef.Relation(RelationRef("t")),
            listOf(RuleSpec("r", "fake", emptyMap())),
            ScopeSpec("observed_at", "start", "end"),
            mapOf("start" to ParameterType.INSTANT, "end" to ParameterType.INSTANT))
        val validator = Validator(DataSourceRegistry.of("fake" to adapter), RuleRegistry.of(listOf(provider)),
            StaticConfigSource(ConfigSnapshot(listOf(suite), "hash")))
        val start = Instant.parse("2025-01-01T00:00:00Z")
        assertEquals(ValidationStatus.ERROR, validator.validate(
            ValidationRequest("suite", mapOf("start" to start, "end" to start))).status)
        assertFalse(adapter.opened)
        assertEquals(ValidationStatus.PASS, validator.validate(
            ValidationRequest("suite", mapOf("start" to start, "end" to start.plusSeconds(60)))).status)
        assertEquals(start, adapter.scope?.from)
    }

    @Test
    fun `invalid config fails closed and stale config remains error`() {
        val adapter = FakeAdapter()
        val suite = SuiteSpec("suite", "fake", DatasetRef.Relation(RelationRef("t")),
            listOf(RuleSpec("r", "fake", emptyMap())))
        val stale = ConfigSource { validate ->
            val snapshot = ConfigSnapshot(listOf(suite), "old")
            validate(snapshot)
            ConfigLoad(snapshot, "new configuration is invalid")
        }
        val report = Validator(DataSourceRegistry.of("fake" to adapter),
            RuleRegistry.of(listOf(provider)), stale).validate(ValidationRequest("suite"))
        assertEquals(ValidationStatus.ERROR, report.status)
        assertEquals("old", report.configHash)
        assertEquals(ValidationStatus.PASS, report.results.single().status)
        assertTrue(report.configStale)
    }

    @Test
    fun `expired suite budget preserves the failure that made the context unusable`() {
        val adapter = FakeAdapter { budget ->
            Thread.sleep(budget.remainingMillis + 10)
            throw ValidationException("CANCEL_UNCONFIRMED", "Query termination could not be confirmed")
        }
        val report = validator(adapter, listOf(RuleSpec("first", "fake"), RuleSpec("second", "fake")))
            .validate(ValidationRequest("suite", budget = RunBudget(timeout = Duration.ofSeconds(1))))
        assertEquals(ValidationStatus.ERROR, report.status)
        assertEquals(listOf("CANCEL_UNCONFIRMED", "NOT_EXECUTED"), report.results.map { it.code })
        assertEquals("CANCEL_UNCONFIRMED", report.executionErrorCode)
        assertEquals(report.results.first().reason, report.executionError)
        assertEquals(1, adapter.handlesClosed)
        assertTrue(adapter.closed)
    }

    @Test
    fun `slow cooperative cleanup reports an expired suite budget`() {
        val adapter = FakeAdapter(beforeClose = { request ->
            Thread.sleep(request.budget.timeout.toMillis() + 10)
        })
        val report = validator(adapter, listOf(RuleSpec("r", "fake")))
            .validate(ValidationRequest("suite", budget = RunBudget(timeout = Duration.ofSeconds(1))))
        assertEquals(ValidationStatus.PASS, report.results.single().status)
        assertEquals(ValidationStatus.ERROR, report.status)
        assertEquals("TIMEOUT", report.executionErrorCode)
        assertTrue(adapter.closed)
    }

    @Test
    fun `custom provider can evaluate multiple operations in one pinned context`() {
        val adapter = FakeAdapter()
        val custom = object : RuleProvider {
            override val type = "custom"
            override fun validate(rule: RuleSpec) = Unit
            override fun planOperations(rule: RuleSpec, request: ExecutionRequest) = listOf(
                PlanOperation(rule.copy(options = mapOf("violations" to 1L)), request),
                PlanOperation(rule.copy(options = mapOf("violations" to 2L)), request),
            )
            override fun evaluate(rule: RuleSpec, result: QueryResult): RuleOutcome =
                error("Multi-operation evaluation expected")
            override fun evaluateOperations(rule: RuleSpec, results: List<QueryResult>) =
                RuleOutcome(violations = results.sumOf { it.rows.single().getValue("violations") as Long })
        }
        val suite = SuiteSpec("suite", "fake", DatasetRef.Relation(RelationRef("t")),
            listOf(RuleSpec("custom", "custom", maxFailures = 3)))
        val report = Validator(DataSourceRegistry.of("fake" to adapter), RuleRegistry.of(listOf(custom)),
            StaticConfigSource(ConfigSnapshot(listOf(suite), "hash"))).validate(ValidationRequest("suite"))
        assertEquals(ValidationStatus.PASS, report.status)
        assertEquals(3, report.results.single().violations)
        assertEquals(2, adapter.handlesClosed)
        assertTrue(adapter.closed)

        val statementAdapter = FakeAdapter()
        val statementReport = Validator(DataSourceRegistry.of("fake" to statementAdapter),
            RuleRegistry.of(listOf(custom)), StaticConfigSource(ConfigSnapshot(
                listOf(suite.copy(consistency = ConsistencyMode.STATEMENT)), "hash")))
            .validate(ValidationRequest("suite"))
        assertEquals(ValidationStatus.ERROR, statementReport.status)
        assertEquals("UNSUPPORTED_CONSISTENCY", statementReport.results.single().code)
        assertEquals(0, statementAdapter.handlesClosed)
    }

    @Test
    fun `static configuration captures immutable collections`() {
        val adapter = FakeAdapter()
        val options = mutableMapOf<String, Any?>("violations" to 0L)
        val source = StaticConfigSource(ConfigSnapshot(listOf(
            SuiteSpec("suite", "fake", DatasetRef.Relation(RelationRef("t")),
                listOf(RuleSpec("r", "fake", options)))), "hash"))
        options["violations"] = 100L
        val report = Validator(DataSourceRegistry.of("fake" to adapter), RuleRegistry.of(listOf(provider)),
            source).validate(ValidationRequest("suite"))
        assertEquals(ValidationStatus.PASS, report.status)
    }

    @Test
    fun `portable temporal precision is checked and reference time is normalized`() {
        val adapter = FakeAdapter()
        val suite = SuiteSpec("suite", "fake", DatasetRef.Relation(RelationRef("t")),
            listOf(RuleSpec("r", "fake")), ScopeSpec("observed_at", "from", "to"),
            mapOf("from" to ParameterType.INSTANT, "to" to ParameterType.INSTANT))
        val validator = Validator(DataSourceRegistry.of("fake" to adapter), RuleRegistry.of(listOf(provider)),
            StaticConfigSource(ConfigSnapshot(listOf(suite), "hash")))
        val from = Instant.parse("2026-01-01T00:00:00Z")
        val to = from.plusSeconds(10)
        assertEquals(ValidationStatus.ERROR, validator.validate(ValidationRequest("suite",
            mapOf("from" to from.plusNanos(1), "to" to to))).status)
        val report = validator.validate(ValidationRequest("suite", mapOf("from" to from, "to" to to),
            referenceTime = to.plusNanos(999)))
        assertEquals(ValidationStatus.PASS, report.status)
        assertEquals(to, report.referenceTime)
    }

    private fun validator(adapter: FakeAdapter, rules: List<RuleSpec>) = Validator(
        DataSourceRegistry.of("fake" to adapter), RuleRegistry.of(listOf(provider)),
        StaticConfigSource(ConfigSnapshot(listOf(SuiteSpec("suite", "fake",
            DatasetRef.Relation(RelationRef("t")), rules)), "hash")))

    private class FakeAdapter(
        private val beforeClose: (ExecutionRequest) -> Unit = {},
        private val beforeOutcome: (RemainingBudget) -> Unit = {},
    ) : DataPlatformAdapter {
        override val descriptor = AdapterDescriptor("fake", "1")
        var opened = false
        var closed = false
        var handlesClosed = 0
        var scope: ResolvedScope? = null
        override fun open(request: ExecutionRequest): RunContext {
            opened = true
            scope = request.scope
            return object : RunContext {
                override val consistency = ConsistencyEvidence(request.suite.consistency, "fake snapshot")
                override fun compile(operation: PlanOperation): CompiledPlan =
                    CompiledPlan("fake", listOf(BoundValue(operation.rule.options["violations"] ?: 0L),
                        BoundValue(operation.rule.options["skipped"] ?: 0L)))
                override fun start(query: CompiledPlan, budget: RemainingBudget): ExecutionHandle =
                    object : ExecutionHandle {
                        override val executionId = "fake"
                        override fun awaitOutcome(budget: RemainingBudget): QueryResult {
                            beforeOutcome(budget)
                            return QueryResult(listOf(mapOf("violations" to query.bindings[0].value,
                                "skipped" to query.bindings[1].value)), listOf("violations", "skipped"))
                        }
                        override fun requestCancel() = true
                        override fun terminalStatus() = TerminalStatus.SUCCEEDED
                        override fun close() { handlesClosed++ }
                    }
                override fun close() {
                    beforeClose(request)
                    closed = true
                }
            }
        }
    }
}
