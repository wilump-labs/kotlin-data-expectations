package io.github.kdataexpectations.trino

import io.github.kdataexpectations.core.ConsistencyMode
import io.github.kdataexpectations.core.DatasetRef
import io.github.kdataexpectations.core.ExecutionRequest
import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.RuleSpec
import io.github.kdataexpectations.core.RunBudget
import io.github.kdataexpectations.core.SuiteSpec
import io.github.kdataexpectations.core.ValidationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLFeatureNotSupportedException
import java.sql.SQLRecoverableException
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class TrinoAdmissionTest {
    private val request = ExecutionRequest(
        SuiteSpec("fixture", "trino", DatasetRef.Relation(RelationRef("t", "s", "iceberg")),
            listOf(RuleSpec("rows", "row_count_between", mapOf("min" to 1))), consistency = ConsistencyMode.STATEMENT),
        null, emptyMap(), Instant.EPOCH, RunBudget(),
    )

    @ParameterizedTest
    @ValueSource(strings = ["getAutoCommit", "unwrap"])
    fun `transport failure during setup evicts the lease before pool return`(failedMethod: String) {
        val probe = Probe(failedMethod = failedMethod)
        val adapter = TrinoAdapter(probe.source, discardConnection = probe::evict)

        val error = assertFailsWith<ValidationException> { adapter.open(request) }
        assertEquals("CONNECTION_ERROR", error.code)
        assertEquals(1, probe.evictions)
        assertEquals(0, probe.closes)
    }

    @Test
    fun `damaged wrapper with no physical eviction leaves the lease checked out`() {
        val probe = Probe(failedMethod = "getAutoCommit")
        val adapter = TrinoAdapter(probe.source)

        val error = assertFailsWith<ValidationException> { adapter.open(request) }
        assertEquals("RESOURCE_ERROR", error.code)
        assertEquals("CONNECTION_ERROR", (error.suppressed.single() as ValidationException).code)
        assertEquals(0, probe.closes)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `healthy wrong driver or caller-owned transaction is released normally`(autoCommit: Boolean) {
        val probe = Probe(autoCommit = autoCommit)
        val adapter = TrinoAdapter(probe.source, discardConnection = probe::evict)

        val error = assertFailsWith<ValidationException> { adapter.open(request) }
        assertEquals("UNSUPPORTED_CAPABILITY", error.code)
        assertEquals(0, probe.evictions)
        assertEquals(1, probe.closes)
    }

    private class Probe(failedMethod: String? = null, autoCommit: Boolean = true) {
        var closes = 0
            private set
        var evictions = 0
            private set

        private val connection = proxy<Connection> { method ->
            if (method == failedMethod) throw SQLRecoverableException("Fixture transport failure", "08006")
            when (method) {
                "getAutoCommit" -> autoCommit
                "unwrap" -> throw SQLFeatureNotSupportedException("Fixture is not the Trino driver")
                "close" -> { closes++; null }
                else -> error("Unexpected connection call: $method")
            }
        }

        val source = proxy<DataSource> { method ->
            check(method == "getConnection") { "Unexpected source call: $method" }
            connection
        }

        fun evict(damaged: Connection) {
            assertSame(connection, damaged)
            evictions++
        }

        private inline fun <reified T : Any> proxy(crossinline call: (String) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
                call(method.name)
            } as T
    }
}
