package io.github.kdataexpectations.jdbc

import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.sql.H2Dialect
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.*

class DeadlineAdmissionTest {
    @Test
    fun `slow connection acquisition exhausts the cooperative budget before setup queries`() {
        var acquired = false
        var startedSetupQuery = false
        var aborted = false
        val connection = Proxy.newProxyInstance(Connection::class.java.classLoader,
            arrayOf(Connection::class.java)) { _, method, _ ->
            when (method.name) {
                "getAutoCommit" -> true
                "isReadOnly" -> false
                "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED
                "isClosed" -> aborted
                "abort" -> { aborted = true; null }
                "close" -> null
                else -> error("Unexpected connection method: ${method.name}")
            }
        } as Connection

        val source = Proxy.newProxyInstance(DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java)) { _, method, _ ->
            check(method.name == "getConnection")
            acquired = true
            Thread.sleep(50)
            connection
        } as DataSource

        val adapter = object : JdbcAdapter(source, H2Dialect, AdapterDescriptor("h2", "test")) {
            override fun configureSession(
                connection: Connection,
                request: ExecutionRequest,
                remainingTimeout: () -> Int,
            ): () -> Unit {
                remainingTimeout()
                startedSetupQuery = true
                return {}
            }
            override fun verifySnapshotRelation(connection: Connection, relation: RelationRef, timeout: Int) = Unit
            override fun consistencyDetails(mode: ConsistencyMode) = "fixture"
        }
        val suite = SuiteSpec("suite", "local", DatasetRef.Relation(RelationRef("table")),
            listOf(RuleSpec("check", "not_null", mapOf("column" to "col"))),
            consistency = ConsistencyMode.STATEMENT)
        val request = ExecutionRequest(suite, null, emptyMap(), Instant.EPOCH,
            RunBudget(timeout = Duration.ofMillis(5)))

        val unsupported = assertFailsWith<ValidationException> {
            adapter.open(request.copy(budget = request.budget.copy(required = true)))
        }
        assertEquals("UNSUPPORTED_CAPABILITY", unsupported.code)
        assertFalse(acquired)

        val timeout = assertFailsWith<ValidationException> { adapter.open(request) }
        assertEquals("TIMEOUT", timeout.code)
        assertTrue(acquired)
        assertTrue(aborted)
        assertFalse(startedSetupQuery)
    }
}
