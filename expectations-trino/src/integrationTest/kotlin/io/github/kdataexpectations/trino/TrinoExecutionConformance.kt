package io.github.kdataexpectations.trino

import io.github.kdataexpectations.core.ConsistencyMode
import io.github.kdataexpectations.core.DatasetRef
import io.github.kdataexpectations.core.ExecutionRequest
import io.github.kdataexpectations.core.NativeQueryPlan
import io.github.kdataexpectations.core.PlanOperation
import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.RemainingBudget
import io.github.kdataexpectations.core.RuleSpec
import io.github.kdataexpectations.core.RunBudget
import io.github.kdataexpectations.core.SuiteSpec
import io.github.kdataexpectations.core.TerminalStatus
import io.github.kdataexpectations.core.ValidationException
import io.github.kdataexpectations.core.ValidationStatus
import io.github.kdataexpectations.testkit.Conformance
import io.trino.jdbc.TrinoDataSource
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal object TrinoExecutionConformance {
    fun verifyMetrics(fixture: TrinoIcebergFixture) {
        val schema = fixture.createSchema()
        val table = "iceberg.$schema.scan_values"
        fixture.writer.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE $table AS SELECT n AS id, 2 * n AS metric FROM UNNEST(sequence(1, 5000)) AS t(n)")
            }
        }
        val rule = RuleSpec("metric-sum", "aggregate_between", mapOf("aggregate" to "sum", "column" to "metric", "min" to 25_005_000))
        val suite = SuiteSpec("scan", "fixture", DatasetRef.Relation(RelationRef("scan_values", schema, "iceberg")), listOf(rule))
        val observations = mutableListOf<TrinoQueryObservation>()
        val regular = TrinoAdapter(fixture.reader, queryObserver = observations::add)
        val report = Conformance.validate(regular, suite)
        assertEquals(ValidationStatus.PASS, report.status, report.toString())
        val evidence = observations.single()
        val id = assertNotNull(evidence.queryId)
        assertEquals(id, report.results.single().executionId)
        assertEquals(TerminalStatus.SUCCEEDED, evidence.terminalStatus)
        assertTrue(assertNotNull(evidence.physicalInputBytes) > 0, "Expected physical Iceberg input in $evidence")
        assertTrue(assertNotNull(evidence.processedRows) > 0, "Expected processed Iceberg rows in $evidence")

        val explain = fixture.reader.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("EXPLAIN (TYPE IO) SELECT SUM(metric) FROM $table").use { rows ->
                    check(rows.next())
                    rows.getString(1)
                }
            }
        }
        assertTrue(explain.contains("scan_values") && explain.contains("iceberg"), explain)
        println("Trino Iceberg query=$id physicalInputBytes=${evidence.physicalInputBytes} processedRows=${evidence.processedRows} EXPLAIN=$explain")

        val noPolicy = Conformance.validate(TrinoAdapter(fixture.reader, maxScanBytes = 1), suite)
        assertEquals("UNSUPPORTED_CAPABILITY", noPolicy.executionErrorCode, noPolicy.toString())
        val hardDeadline = Conformance.validate(regular, suite, budget = RunBudget(required = true))
        assertEquals("UNSUPPORTED_CAPABILITY", hardDeadline.executionErrorCode, hardDeadline.toString())

        val scanLimitedSource = TrinoDataSource().apply {
            setUrl("${fixture.jdbcUrl}&sessionProperties=query_max_scan_physical_bytes:1B")
            setUser(TrinoIcebergFixture.READER_USER)
            setCatalog("iceberg")
        }
        val terminalObserver = TrinoQueryStatusObserver(fixture.reader)
        val limited = TrinoAdapter(scanLimitedSource, maxScanBytes = 1,
            terminalObserver = { id -> eventually { terminalObserver(id) } })
        val limitedReport = Conformance.validate(limited, suite)
        assertEquals(ValidationStatus.ERROR, limitedReport.status, limitedReport.toString())
        assertEquals("SCAN_BUDGET_EXCEEDED", limitedReport.results.single().code, limitedReport.toString())

        val native = TrinoAdapter(fixture.reader, allowNativeSql = true,
            terminalObserver = { id -> eventually { terminalObserver(id) } })
        val nativeSuite = nativeSuite("SELECT 1 AS metric")
        val request = ExecutionRequest(nativeSuite, null, emptyMap(), Instant.EPOCH, RunBudget())
        native.open(request).use { context ->
            for (timestamp in listOf("2025-11-02 06:15:30.123456789123", "2025-11-02 06:15:30.123456789123 +00:00")) {
                val nativePlan = NativeQueryPlan("trino", "SELECT TIMESTAMP '$timestamp' AS observed_at", emptyList(), table)
                val plan = context.compile(PlanOperation(nativeSuite.rules.single(), request, nativePlan))
                val budget = RemainingBudget(10_000, 10)
                context.start(plan, budget).use { handle ->
                    val error = assertFailsWith<ValidationException> { handle.awaitOutcome(budget) }
                    assertEquals("UNSUPPORTED_TYPE", error.code, error.toString())
                }
            }
        }
    }

    fun verifyCancellation(fixture: TrinoIcebergFixture) {
        val table = "iceberg.${fixture.createSchema()}.execution_input"
        fixture.writer.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE $table AS SELECT n FROM UNNEST(sequence(BIGINT '1', BIGINT '10000')) AS t(n)")
            }
        }
        val slowSql = """
            SELECT a.n + b.n + c.n AS metric
            FROM $table a
            CROSS JOIN $table b
            CROSS JOIN $table c
            WHERE mod(a.n * b.n * c.n, 1000000007) = 1
        """.trimIndent()
        val suite = nativeSuite(slowSql)
        val request = ExecutionRequest(suite, null, emptyMap(), Instant.EPOCH, RunBudget())
        val observations = mutableListOf<TrinoQueryObservation>()
        val observer = TrinoQueryStatusObserver(fixture.reader)
        val adapter = TrinoAdapter(fixture.reader, allowNativeSql = true, queryObserver = observations::add,
            terminalObserver = { id -> eventually { observer(id) } })

        adapter.open(request).use { context ->
            val plan = context.compile(PlanOperation(suite.rules.single(), request))
            val budget = RemainingBudget(20_000, 1)
            context.start(plan, budget).use { execution ->
                val timeout = assertFailsWith<ValidationException> { execution.awaitOutcome(budget) }
                assertEquals("TIMEOUT", timeout.code, timeout.toString())
                assertEquals(TerminalStatus.FAILED, execution.terminalStatus())
                assertEquals(TerminalStatus.FAILED, eventually { observer(execution.executionId) })
            }
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            adapter.open(request).use { context ->
                val plan = context.compile(PlanOperation(suite.rules.single(), request))
                val budget = RemainingBudget(30_000, 30)
                context.start(plan, budget).use { execution ->
                    val pending = executor.submit<ValidationException> {
                        assertFailsWith { execution.awaitOutcome(budget) }
                    }
                    val id = assertNotNull(eventually {
                        val candidate = execution.executionId
                        candidate.takeUnless { it.startsWith("trino-local-") }
                            ?.takeIf { active(fixture.reader, it) }
                    }, "Trino server did not expose the validation query as RUNNING")
                    assertTrue(execution.requestCancel())
                    val failure = pending.get(12, TimeUnit.SECONDS)
                    assertEquals("CANCELLED", failure.code, failure.toString())
                    assertEquals(TerminalStatus.CANCELLED, execution.terminalStatus())
                    assertEquals(TerminalStatus.CANCELLED, eventually { observer(id) })
                }
            }
        } finally {
            executor.shutdownNow()
        }
        assertEquals(listOf(TerminalStatus.FAILED, TerminalStatus.CANCELLED), observations.map { it.terminalStatus })
        assertTrue(observations.all { it.queryId != null }, observations.toString())
        val recovery = Conformance.validate(adapter, nativeSuite("SELECT 1 AS metric"))
        assertEquals(ValidationStatus.PASS, recovery.status, recovery.toString())
    }

    private fun nativeSuite(sql: String) = SuiteSpec("runtime", "fixture", DatasetRef.Query("trino", sql),
        listOf(RuleSpec("rows", "row_count_between", mapOf("min" to 1))), consistency = ConsistencyMode.STATEMENT)

    private fun active(source: DataSource, id: String): Boolean = source.connection.use { connection ->
        connection.prepareStatement("SELECT state FROM system.runtime.queries WHERE query_id = ?").use { statement ->
            statement.queryTimeout = 2
            statement.setString(1, id)
            statement.executeQuery().use { rows -> rows.next() && rows.getString(1) == "RUNNING" }
        }
    }

    private fun <T : Any> eventually(read: () -> T?): T? {
        val deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos()
        do {
            read()?.let { return it }
            Thread.sleep(50)
        } while (System.nanoTime() < deadline)
        return null
    }
}
