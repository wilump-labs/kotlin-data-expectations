package io.github.kdataexpectations.trino

import io.github.kdataexpectations.core.ConsistencyMode
import io.github.kdataexpectations.core.DatasetRef
import io.github.kdataexpectations.core.ExecutionRequest
import io.github.kdataexpectations.core.ParameterType
import io.github.kdataexpectations.core.PlanOperation
import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.RemainingBudget
import io.github.kdataexpectations.core.RuleSpec
import io.github.kdataexpectations.core.RunBudget
import io.github.kdataexpectations.core.RunContext
import io.github.kdataexpectations.core.ScopeSpec
import io.github.kdataexpectations.core.SuiteSpec
import io.github.kdataexpectations.core.ValidationException
import io.github.kdataexpectations.core.ValidationStatus.ERROR
import io.github.kdataexpectations.core.ValidationStatus.FAIL
import io.github.kdataexpectations.core.ValidationStatus.PASS
import io.github.kdataexpectations.testkit.Conformance
import io.github.kdataexpectations.testkit.verifyFractionalDeviations
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class TrinoIcebergIntegrationTest {
    private lateinit var fixture: TrinoIcebergFixture
    private val executionBudget = RemainingBudget(30_000, 30)

    @BeforeAll
    fun startFixture() {
        fixture = TrinoIcebergFixture.start()
    }

    @AfterAll
    fun stopFixture() {
        if (::fixture.isInitialized) fixture.close()
    }

    @Test
    fun `query statistics and supported scan-budget policy are observed`() {
        TrinoExecutionConformance.verifyMetrics(fixture)
    }

    @Test
    fun `timed out and cancelled queries reach a confirmed server terminal state`() {
        TrinoExecutionConformance.verifyCancellation(fixture)
    }

    @Test
    fun `integer anomaly reports retain fractional deviation`() {
        val schema = fixture.createSchema()
        val writer = fixture.dataSource(TrinoIcebergFixture.WRITER_USER, schema)
        verifyFractionalDeviations(TrinoAdapter(fixture.reader), writer, schema, "iceberg")
    }

    @Test
    fun `native Iceberg executes the shared P0 rules`() {
        val schema = fixture.createSchema()
        val writer = fixture.dataSource(TrinoIcebergFixture.WRITER_USER, schema)
        val reader = fixture.dataSource(TrinoIcebergFixture.READER_USER, schema)
        val adapter = TrinoAdapter(reader, allowNativeSql = true)
        Conformance.seedIceberg(writer)
        Conformance.verifyStandard(adapter, schema, "iceberg")
        Conformance.verifyTimeSeries(adapter, schema, "iceberg")
        Conformance.verifyBuckets(adapter, schema, "iceberg")
        Conformance.verifyNative(adapter, schema, "trino", "iceberg")
        Conformance.verifyCustomProvider(adapter, TrinoAdapter(reader), schema, "trino", "iceberg")
        Conformance.verifySamples(adapter, schema, "trino", "iceberg")

        val view = countSuite(RelationRef("measurement_view", schema, "iceberg"), 5)
        assertEquals("UNSUPPORTED_CONSISTENCY", Conformance.validate(adapter, view).executionErrorCode)
        execute(writer, "CREATE TABLE empty_measurements (id BIGINT)")
        val empty = countSuite(relation(schema, "empty_measurements"), 0)
        val emptySnapshot = snapshot(writer, "empty_measurements")
        val emptyReport = Conformance.validate(adapter, empty)
        assertEquals(PASS, emptyReport.status, "$emptyReport")
        assertTrue(emptyReport.consistency!!.details.contains(emptySnapshot.toString()))
        assertEquals(PASS, Conformance.validate(adapter, empty.copy(consistency = ConsistencyMode.STATEMENT)).status)
        val standalone = view.copy(dataset = DatasetRef.Relation(RelationRef("nodes", "runtime", "system")),
            rules = listOf(RuleSpec("count", "row_count_between", mapOf("min" to 1))))
        assertEquals("UNSUPPORTED_CONSISTENCY", Conformance.validate(adapter, standalone).executionErrorCode)
        assertEquals(PASS, Conformance.validate(adapter, standalone.copy(consistency = ConsistencyMode.STATEMENT)).status)

        val denied = Conformance.validate(TrinoAdapter(fixture.denied), countSuite(relation(schema, "measurements"), 5))
        assertEquals(ERROR, denied.status)
        assertTrue(denied.executionErrorCode?.isNotBlank() == true, "$denied")
        assertFailsWith<SQLException> { execute(reader, "DELETE FROM measurements") }

        execute(writer, "INSERT INTO observations VALUES ('A', TIMESTAMP '2025-01-01 03:00:00', 900)")
        val rolling = SuiteSpec(
            "duplicate-order", "fixture", DatasetRef.Relation(relation(schema, "observations")),
            listOf(RuleSpec("rolling", "rolling_mean_deviation", mapOf(
                "column" to "amount", "partitionBy" to listOf("series_id"), "orderBy" to listOf("observed_at"),
                "previousRows" to 3, "thresholdPercent" to 20,
            ))),
            scope = ScopeSpec("observed_at", "from", "until"),
            parameters = mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT),
        )
        val window = mapOf("from" to Instant.parse("2025-01-01T03:00:00Z"), "until" to Instant.parse("2025-01-01T04:00:00Z"))
        for (mode in ConsistencyMode.entries) {
            val report = Conformance.validate(adapter, rolling.copy(consistency = mode), window)
            val result = report.results.single()
            assertEquals(ERROR, result.status, "$report")
            assertEquals("INVALID_ORDER_KEY", result.code, "$report")
            assertEquals(1, result.executionIds.size, "$report")
        }
    }

    @Test
    fun `portable comparisons retain decimal and temporal precision`() {
        val schema = fixture.createSchema()
        val writer = fixture.dataSource(TrinoIcebergFixture.WRITER_USER, schema)
        val adapter = TrinoAdapter(fixture.reader)
        execute(writer, """
            CREATE TABLE exact_readings (
                reading DECIMAL(38,9), utc_local TIMESTAMP(6), absolute_time TIMESTAMP(6) WITH TIME ZONE,
                event_day DATE, ready BOOLEAN
            )
        """.trimIndent(), """
            INSERT INTO exact_readings VALUES
                (DECIMAL '9007199254740993.000000001', TIMESTAMP '2025-11-02 06:15:30.123456',
                    TIMESTAMP '2025-11-02 01:15:30.123456 -05:00', DATE '2025-11-02', true),
                (DECIMAL '9007199254740993.000000000', TIMESTAMP '2025-11-02 06:15:30.123457',
                    TIMESTAMP '2025-11-02 01:15:30.123457 -05:00', DATE '2025-11-02', false)
        """.trimIndent())
        val from = Instant.parse("2025-11-02T06:15:30.123456Z")
        val until = from.plusNanos(1_000)
        val expectedTimes = mapOf("utc_local" to LocalDateTime.parse("2025-11-02T06:15:30.123456"), "absolute_time" to from)
        val exact = BigDecimal("9007199254740993.000000001")
        val adjacent = BigDecimal("9007199254740993.000000000")
        val eventDay = LocalDate.parse("2025-11-02")
        val target = relation(schema, "exact_readings")
        for ((column, time) in expectedTimes) {
            val suite = countSuite(target, 1).let { count ->
                count.copy(
                    rules = count.rules + listOf(
                        RuleSpec("exact", "values_between", mapOf("column" to "reading", "min" to exact, "max" to exact)),
                        RuleSpec("adjacent", "values_between",
                            mapOf("column" to "reading", "max" to adjacent),
                            sampleLimit = 1, sampleColumns = listOf("reading", column, "event_day", "ready")),
                        RuleSpec("temporal", "values_between", mapOf("column" to column, "min" to time, "max" to time)),
                        RuleSpec("date", "values_in_set", mapOf("column" to "event_day", "values" to listOf(eventDay))),
                        RuleSpec("boolean", "values_in_set", mapOf("column" to "ready", "values" to listOf(true))),
                    ),
                    scope = ScopeSpec(column, "from", "until", "America/New_York"),
                    parameters = mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT),
                )
            }
            val report = Conformance.validate(adapter, suite, mapOf("from" to from, "until" to until))
            assertEquals(listOf(PASS, PASS, FAIL, PASS, PASS, PASS), report.results.map { it.status }, "$report")
            assertEquals(1L, report.results[0].targetCount)
            assertEquals(1L, report.results[2].violations)
            assertEquals(listOf(mapOf("reading" to exact, column to time, "event_day" to eventDay, "ready" to true)),
                report.results[2].samples)
        }
        val avg = mapOf("aggregate" to "avg", "column" to "reading")
        val average = countSuite(target, 2).copy(rules = listOf(
            RuleSpec("average-lower", "aggregate_between", avg + ("max" to adjacent)),
            RuleSpec("average-upper", "aggregate_between", avg + ("max" to exact)),
        ))
        val averageReport = Conformance.validate(adapter, average)
        assertEquals(listOf(FAIL, PASS), averageReport.results.map { it.status }, "$averageReport")
    }

    @Test
    fun `Iceberg main head remains pinned across writes and rollback`() {
        val schema = fixture.createSchema()
        val writer = fixture.dataSource(TrinoIcebergFixture.WRITER_USER, schema)
        val adapter = TrinoAdapter(fixture.reader)
        val table = "head_history"
        execute(writer, "CREATE TABLE $table (id BIGINT)", "INSERT INTO $table VALUES (1)")
        val oldHead = snapshot(writer, table)
        val suite = countSuite(relation(schema, table), 1)
        val request = request(suite)
        adapter.open(request).use { context ->
            assertTrue(context.consistency.details.contains(oldHead.toString()), "${context.consistency}")
            execute(writer, "INSERT INTO $table VALUES (2), (3)")
            val newHead = snapshot(writer, table)
            assertNotEquals(oldHead, newHead)
            assertPinnedCount(context, request, oldHead, 1)
            val updated = Conformance.validate(adapter, countSuite(relation(schema, table), 3))
            assertEquals(PASS, updated.status, "$updated")
            assertTrue(updated.consistency!!.details.contains(newHead.toString()))

            createHistoricalRefs(schema, table, newHead)
            assertEquals(newHead, snapshot(writer, table, "later_branch"))
            assertEquals(newHead, snapshot(writer, table, "later_tag"))
            execute(writer, "ALTER TABLE $table EXECUTE rollback_to_snapshot($oldHead)")
            assertEquals(oldHead, snapshot(writer, table))
            assertEquals(newHead, snapshot(writer, table, "later_branch"))
            assertEquals(3L, scalar(writer, "SELECT count(*) FROM $table FOR VERSION AS OF 'later_tag'"))
            val rolledBack = Conformance.validate(adapter, suite)
            assertEquals(PASS, rolledBack.status, "$rolledBack")
            assertTrue(rolledBack.consistency!!.details.contains(oldHead.toString()))
            assertPinnedCount(context, request, oldHead, 1)
        }
    }

    @Test
    fun `schema evolution and expiration keep Iceberg reads on their admitted snapshot`() {
        val schema = fixture.createSchema()
        val writer = fixture.dataSource(TrinoIcebergFixture.WRITER_USER, schema)
        val adapter = TrinoAdapter(fixture.reader)
        val table = "snapshot_evolution"
        execute(writer, "CREATE TABLE $table (id BIGINT)", "INSERT INTO $table VALUES (1)")
        val oldHead = snapshot(writer, table)
        val target = relation(schema, table)
        val original = countSuite(target, 1)
        val exists = RuleSpec("detail", "column_exists", mapOf("column" to "detail"))
        val request = request(original.copy(rules = original.rules + exists))
        adapter.open(request).use { context ->
            execute(writer, "ALTER TABLE $table ADD COLUMN detail VARCHAR", "INSERT INTO $table VALUES (2, 'new schema')")
            val newHead = snapshot(writer, table)
            assertNotEquals(oldHead, newHead)
            assertPinnedCount(context, request, oldHead, 1)
            val oldSchema = context.compile(PlanOperation(exists, request))
            val columns = context.start(oldSchema, executionBudget).use { it.awaitOutcome(executionBudget) }.columns
            assertEquals(listOf("id"), columns)

            val newSuite = countSuite(target, 2).let { it.copy(rules = it.rules + exists) }
            val newSchema = Conformance.validate(adapter, newSuite)
            assertEquals(PASS, newSchema.status, "$newSchema")
            assertTrue(newSchema.consistency!!.details.contains(newHead.toString()))

            val compiled = context.compile(PlanOperation(original.rules.single(), request))
            execute(writer, "ALTER TABLE $table EXECUTE expire_snapshots(retention_threshold => '0s')")
            assertEquals(0L, scalar(writer, "SELECT count(*) FROM \"$table\$snapshots\" WHERE snapshot_id = $oldHead"))
            val exception = assertFailsWith<ValidationException> {
                context.start(compiled, executionBudget).use { it.awaitOutcome(executionBudget) }
            }
            assertTrue(exception.code in setOf("QUERY_ERROR", "SCHEMA_CHANGED", "SNAPSHOT_EXPIRED"), exception.toString())
            assertEquals(PASS, Conformance.validate(adapter, newSuite).status)
        }
    }

    @Test
    fun `REST metadata access denial fails snapshot admission for a coordinator admin`() {
        val schema = fixture.createSchema()
        val writer = fixture.dataSource(TrinoIcebergFixture.WRITER_USER, schema)
        val table = "metadata_denied"
        execute(writer, "CREATE TABLE $table (id BIGINT)", "INSERT INTO $table VALUES (1)")
        val adapter = TrinoAdapter(writer)
        val primary = countSuite(relation(schema, table), 1)
        assertEquals(PASS, Conformance.validate(adapter, primary).status)

        val locked = primary.copy(dataset = DatasetRef.Relation(RelationRef(table, schema, TrinoIcebergFixture.DENIED_CATALOG)))
        val attemptsBefore = fixture.metadataProxyLogs.lineSequence().count { "403 GET /v1/" in it }
        val report = Conformance.validate(adapter, locked, budget = RunBudget(
            timeout = Duration.ofSeconds(15), statementTimeout = Duration.ofSeconds(5),
        ))
        assertEquals(ERROR, report.status, "$report")
        assertTrue(report.executionErrorCode in setOf("QUERY_ERROR", "UNSUPPORTED_CONSISTENCY"), "$report")
        assertEquals(null, report.consistency)
        assertTrue(fixture.metadataProxyLogs.lineSequence().count { "403 GET /v1/" in it } > attemptsBefore)
    }

    @Test
    @Order(Int.MAX_VALUE)
    fun `a catalog outage rejects fresh Iceberg snapshot admission`() {
        val schema = fixture.createSchema()
        val writer = fixture.dataSource(TrinoIcebergFixture.WRITER_USER, schema)
        val table = "catalog_outage"
        execute(writer, "CREATE TABLE $table (id BIGINT)", "INSERT INTO $table VALUES (1)")
        val suite = countSuite(relation(schema, table), 1)
        assertTrue(snapshot(writer, table) >= 0)
        fixture.stopCatalog()

        val budget = RunBudget(timeout = Duration.ofSeconds(15), statementTimeout = Duration.ofSeconds(5))
        val report = Conformance.validate(TrinoAdapter(fixture.reader), suite, budget = budget)
        assertEquals(ERROR, report.status, "$report")
        assertTrue(report.executionErrorCode in setOf("QUERY_ERROR", "TIMEOUT", "CONNECTION_ERROR", "CANCEL_UNCONFIRMED"),
            "$report")
        assertEquals(null, report.consistency)
    }

    private fun relation(schema: String, table: String) = RelationRef(table, schema, "iceberg")

    private fun countSuite(relation: RelationRef, count: Int) = SuiteSpec(
        "iceberg-${relation.name}", "fixture", DatasetRef.Relation(relation),
        listOf(RuleSpec("count", "row_count_between", mapOf("min" to count, "max" to count))),
    )

    private fun request(suite: SuiteSpec) = ExecutionRequest(suite, null, emptyMap(), Conformance.baseInstant, RunBudget())

    private fun assertPinnedCount(context: RunContext, request: ExecutionRequest, currentHead: Long, expected: Long) {
        val plan = context.compile(PlanOperation(request.suite.rules.first(), request))
        assertTrue("FOR VERSION AS OF BIGINT '$currentHead'" in plan.sql, plan.sql)
        val outcome = context.start(plan, executionBudget).use { it.awaitOutcome(executionBudget) }
        assertEquals(expected, (outcome.rows.single().getValue("dq_target") as Number).toLong())
    }

    private fun execute(source: DataSource, vararg commands: String) {
        source.connection.use { connection ->
            connection.createStatement().use { statement ->
                commands.forEach { statement.execute(it) }
            }
        }
    }

    private fun snapshot(source: DataSource, table: String, reference: String = "main") =
        scalar(source, "SELECT snapshot_id FROM \"$table\$refs\" WHERE name = '$reference'")

    private fun scalar(source: DataSource, sql: String): Long = source.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                check(result.next()) { sql }
                result.getLong(1).also { check(!result.next()) { sql } }
            }
        }
    }

    private fun createHistoricalRefs(schema: String, table: String, newHead: Long) {
        val body = """
            {
              "identifier": {"namespace": ["$schema"], "name": "$table"},
              "requirements": [{"type": "assert-ref-snapshot-id", "ref": "main", "snapshot-id": $newHead}],
              "updates": [
                {"action": "set-snapshot-ref", "ref-name": "later_branch", "type": "branch", "snapshot-id": $newHead},
                {"action": "set-snapshot-ref", "ref-name": "later_tag", "type": "tag", "snapshot-id": $newHead}
              ]
            }
        """.trimIndent()
        val request = HttpRequest.newBuilder(URI.create("${fixture.restUrl}/v1/namespaces/$schema/tables/$table"))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(20))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body())
    }
}
