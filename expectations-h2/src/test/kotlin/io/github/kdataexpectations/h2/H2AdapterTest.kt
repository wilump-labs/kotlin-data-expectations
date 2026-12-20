package io.github.kdataexpectations.h2

import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.testkit.Conformance
import io.github.kdataexpectations.testkit.FixtureDataSource
import io.github.kdataexpectations.testkit.MetricBatching
import io.github.kdataexpectations.testkit.TemporalConformance
import io.github.kdataexpectations.testkit.verifyFractionalDeviations
import io.github.kdataexpectations.core.*
import java.util.UUID
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith
import java.sql.SQLException

class H2AdapterTest {
    @Test
    fun `integer anomaly reports retain fractional deviation`() {
        val url = "jdbc:h2:mem:deviation_${UUID.randomUUID()};DATABASE_TO_LOWER=TRUE"
        val writer = FixtureDataSource(url, "sa", "")
        writer.connection.use { _ ->
            verifyFractionalDeviations(H2Adapter(writer), writer, "public")
        }
    }

    @Test
    fun `native H2 executes the shared validation contract`() {
        val url = "jdbc:h2:mem:conformance_${UUID.randomUUID()};DATABASE_TO_LOWER=TRUE"
        val writer = FixtureDataSource(url, "sa", "")
        writer.connection.use { admin ->
            try {
                Conformance.seed(writer, mysql = false)
                admin.createStatement().use { statement ->
                    statement.executeUpdate("CREATE USER validator PASSWORD 'fixture-read-only'")
                    statement.executeUpdate("GRANT SELECT ON SCHEMA public TO validator")
                }
                val reader = FixtureDataSource(url, "validator", "fixture-read-only")
                val adapter = H2Adapter(reader, allowNativeSql = true)
                Conformance.verifyStandard(adapter, "public")
                Conformance.verifyTimeSeries(adapter, "public")
                Conformance.verifyBuckets(adapter, "public")
                TemporalConformance.verify(adapter, writer, "public", mysql = false)
                Conformance.verifyNative(adapter, "public", "h2")
                Conformance.verifyCustomProvider(adapter, H2Adapter(reader), "public", "h2")
                Conformance.verifyAliasAndPrecision(adapter, writer, "public", mysql = false)
                Conformance.verifySamples(adapter, "public", "h2")
                Conformance.verifyRelationBoundary(adapter, "public", mysql = false)
                Conformance.verifySnapshot(adapter, writer, "public")
                Conformance.verifySnapshotSamples(adapter, writer, "public", mysql = false)
                Conformance.verifyAnomalyEdges(adapter, writer, "public", mysql = false)
                Conformance.verifyRuleMatrix(adapter, writer, "public", mysql = false)
                Conformance.verifyExecutionBoundary(adapter, "public")
                Conformance.verifyPerformance(adapter, writer, "public", mysql = false)
                MetricBatching.verify(adapter, writer, "public")
                var timedOutSessionClosed = false
                val deadlineAdapter = H2Adapter(reader, allowNativeSql = true, discardConnection = { connection ->
                    // FixtureDataSource supplies bare DriverManager connections.
                    connection.close()
                    timedOutSessionClosed = connection.isClosed
                })
                Conformance.verifyDeadline(deadlineAdapter, "public", "h2")
                check(timedOutSessionClosed) { "The timed-out H2 validation must dispose its physical connection" }
                val linkedUrl = "jdbc:h2:mem:external_${UUID.randomUUID()};DATABASE_TO_LOWER=TRUE"
                FixtureDataSource(linkedUrl, "sa", "").connection.use { external ->
                    external.createStatement().use { it.executeUpdate("CREATE TABLE source_rows(id INT)") }
                    admin.createStatement().use {
                        it.executeUpdate("CREATE LINKED TABLE linked_rows('org.h2.Driver', '$linkedUrl', 'sa', '', 'public', 'source_rows')")
                    }
                    val suite = SuiteSpec("linked", "fixture", DatasetRef.Relation(RelationRef("linked_rows", "public")),
                        listOf(RuleSpec("count", "row_count_between", mapOf("min" to 0))))
                    val report = Conformance.validate(adapter, suite)
                    kotlin.test.assertEquals(ValidationStatus.ERROR, report.status)
                    kotlin.test.assertEquals("UNSUPPORTED_CONSISTENCY", report.executionErrorCode)
                    admin.createStatement().use { it.executeUpdate("DROP TABLE linked_rows") }
                }
                assertFailsWith<SQLException> {
                    reader.connection.use { connection ->
                        connection.createStatement().use { it.executeUpdate("DELETE FROM measurements") }
                    }
                }
            } finally {
                admin.createStatement().use { it.execute("SHUTDOWN") }
            }
        }
    }
    @Test
    fun `snapshot rejects concurrent DDL even when replacement has identical schema`() {
        val url = "jdbc:h2:mem:ddl_${UUID.randomUUID()};DATABASE_TO_LOWER=TRUE"
        val writer = FixtureDataSource(url, "sa", "")
        writer.connection.use { admin ->
            admin.createStatement().use { statement ->
                statement.execute("CREATE TABLE drift (metric INTEGER)")
                statement.execute("INSERT INTO drift VALUES (1)")
            }
            val adapter = H2Adapter(writer)
            val rule = RuleSpec("count", "row_count_between", mapOf("min" to 1, "max" to 1))
            val suite = SuiteSpec("snapshot", "local", DatasetRef.Relation(RelationRef("drift", "public")),
                listOf(rule))
            val request = ExecutionRequest(suite, null, emptyMap(), java.time.Instant.EPOCH, RunBudget())
            val budget = RemainingBudget(30_000, 30)
            val error = assertFailsWith<ValidationException> {
                adapter.open(request).use { context ->
                    context.start(context.compile(PlanOperation(rule, request)), budget).use {
                        it.awaitOutcome(budget)
                    }
                    writer.connection.use { connection ->
                        connection.createStatement().use { statement ->
                            statement.execute("DROP TABLE drift")
                            statement.execute("CREATE TABLE drift (metric INTEGER)")
                            statement.execute("INSERT INTO drift VALUES (2), (3)")
                        }
                    }
                    context.start(context.compile(PlanOperation(rule, request)), budget).use {
                        it.awaitOutcome(budget)
                    }
                }
            }
            kotlin.test.assertEquals("SCHEMA_CHANGED", error.code)
            admin.createStatement().use { it.execute("SHUTDOWN") }
        }
    }
}
