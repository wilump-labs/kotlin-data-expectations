package io.github.kdataexpectations.mysql

import io.github.kdataexpectations.core.ConsistencyMode
import io.github.kdataexpectations.core.DataPlatformAdapter
import io.github.kdataexpectations.core.DatasetRef
import io.github.kdataexpectations.core.ExecutionRequest
import io.github.kdataexpectations.core.PlanOperation
import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.RemainingBudget
import io.github.kdataexpectations.core.RuleSpec
import io.github.kdataexpectations.core.RunBudget
import io.github.kdataexpectations.core.RunContext
import io.github.kdataexpectations.core.SuiteSpec
import io.github.kdataexpectations.core.TerminalStatus
import io.github.kdataexpectations.core.ValidationException
import io.github.kdataexpectations.core.ValidationStatus
import io.github.kdataexpectations.testkit.Conformance
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal fun verifyConnectionLoss(reader: DataSource, writer: DataSource) {
    val trackedReader = TrackedMysqlReader(reader)
    val mysql = MysqlAdapter(trackedReader)
    val disconnected = object : DataPlatformAdapter by mysql {
        override fun open(request: ExecutionRequest): RunContext {
            val context = mysql.open(request)
            try {
                // Disconnect only the reader session created for this validation in the fixture container.
                val session = trackedReader.sessionId
                writer.connection.use { connection ->
                    connection.createStatement().use { it.execute("KILL CONNECTION $session") }
                    awaitFixtureState("disconnected") { connection.fixtureCommand(session) == null }
                }
                return context
            } catch (failure: Throwable) {
                context.close()
                throw failure
            }
        }
    }
    val rule = RuleSpec("count", "row_count_between", mapOf("min" to 5, "max" to 5))
    val suite = SuiteSpec("connection-loss", "fixture", DatasetRef.Relation(RelationRef("measurements", "expectations")),
        listOf(rule, rule.copy(id = "following")), consistency = ConsistencyMode.STATEMENT)

    val failure = Conformance.validate(disconnected, suite)
    assertEquals(ValidationStatus.ERROR, failure.status)
    assertEquals("CONNECTION_ERROR", failure.executionErrorCode)
    assertEquals(listOf(ValidationStatus.ERROR, ValidationStatus.SKIPPED), failure.results.map { it.status })
    assertTrue(failure.results.first().reason.orEmpty().contains("SQLState 08"))
    assertEquals(ValidationStatus.PASS, Conformance.validate(MysqlAdapter(reader), suite).status)
}

internal fun verifyCancellation(reader: DataSource, writer: DataSource) {
    val trackedReader = TrackedMysqlReader(reader)
    val adapter = MysqlAdapter(trackedReader, allowNativeSql = true)
    val rule = RuleSpec("count", "row_count_between", mapOf("min" to 0))
    val suite = SuiteSpec("cancel-running", "fixture", DatasetRef.Query("mysql",
        "SELECT a.id FROM perf_observations a CROSS JOIN perf_observations b WHERE MOD(a.id*b.id, 1000000007) = 1"),
        listOf(rule), consistency = ConsistencyMode.STATEMENT)
    val request = ExecutionRequest(suite, null, emptyMap(), Instant.EPOCH, RunBudget())
    val budget = RemainingBudget(30_000, 30)
    val worker = Executors.newSingleThreadExecutor()
    try {
        writer.connection.use { admin ->
            adapter.open(request).use { context ->
                context.start(context.compile(PlanOperation(rule, request)), budget).use { handle ->
                    val execution = worker.submit<ValidationException> {
                        assertFailsWith<ValidationException> { handle.awaitOutcome(budget) }
                    }
                    awaitFixtureState("executing the metric query") {
                        admin.fixtureCommand(trackedReader.sessionId) == "Query"
                    }
                    assertTrue(handle.requestCancel())
                    assertEquals("CANCEL_UNCONFIRMED", execution.get(10, TimeUnit.SECONDS).code)
                    assertEquals(TerminalStatus.UNKNOWN, handle.terminalStatus())
                    awaitFixtureState("finished after cancellation") {
                        admin.fixtureCommand(trackedReader.sessionId) != "Query"
                    }
                }
            }
            awaitFixtureState("disposed after cancellation") { admin.fixtureCommand(trackedReader.sessionId) == null }
        }
    } finally {
        worker.shutdownNow()
    }
    val healthy = suite.copy(dataset = DatasetRef.Relation(RelationRef("measurements", "expectations")))
    assertEquals(ValidationStatus.PASS, Conformance.validate(MysqlAdapter(reader), healthy).status)
}

private class TrackedMysqlReader(private val source: DataSource) : DataSource by source {
    var sessionId = 0L
        private set

    override fun getConnection(): Connection {
        val connection = source.connection
        try {
            sessionId = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT CONNECTION_ID()").use { rows ->
                    check(rows.next())
                    rows.getLong(1)
                }
            }
            return connection
        } catch (failure: Throwable) {
            connection.close()
            throw failure
        }
    }
}

private fun Connection.fixtureCommand(session: Long): String? =
    prepareStatement("SELECT COMMAND FROM information_schema.PROCESSLIST WHERE ID = ?").use { statement ->
        statement.setLong(1, session)
        statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
    }

private fun awaitFixtureState(state: String, test: () -> Boolean) {
    val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
    while (!test()) {
        check(System.nanoTime() < deadline) { "Fixture MySQL reader did not reach state $state" }
        Thread.sleep(25)
    }
}
