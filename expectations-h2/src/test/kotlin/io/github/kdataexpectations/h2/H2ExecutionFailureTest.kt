package io.github.kdataexpectations.h2

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.sql.BuiltInRules
import io.github.kdataexpectations.testkit.FixtureDataSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLRecoverableException
import java.sql.SQLTimeoutException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class H2ExecutionFailureTest {
    private val rule = RuleSpec("count", "row_count_between", mapOf("min" to 1, "max" to 1))
    private val suite = SuiteSpec("deadline", "local", DatasetRef.Relation(RelationRef("measurements", "public")),
        listOf(rule, rule.copy(id = "following")), consistency = ConsistencyMode.STATEMENT)
    private val request = ExecutionRequest(suite, null, emptyMap(), Instant.EPOCH, RunBudget())

    @Test
    fun `saturated Hikari pool reports acquisition failure and recovers when its lease is returned`() = withDatabase { url, _ ->
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = url
            username = "sa"
            maximumPoolSize = 1
            connectionTimeout = 250
        }).use { pool ->
            val adapter = H2Adapter(pool, discardConnection = pool::evictConnection)
            pool.connection.use {
                val required = validate(adapter, RunBudget(required = true))
                assertEquals("UNSUPPORTED_CAPABILITY", required.executionErrorCode)
                assertEquals(listOf(ValidationStatus.SKIPPED, ValidationStatus.SKIPPED), required.results.map { it.status })

                val saturated = validate(adapter)
                assertEquals(ValidationStatus.ERROR, saturated.status)
                assertEquals("CONNECTION_ERROR", saturated.executionErrorCode)
                assertEquals(listOf(ValidationStatus.SKIPPED, ValidationStatus.SKIPPED), saturated.results.map { it.status })
                assertEquals(1, pool.hikariPoolMXBean.activeConnections)
            }
            assertEquals(ValidationStatus.PASS, validate(adapter).status)
            assertEquals(0, pool.hikariPoolMXBean.activeConnections)
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1250])
    fun `successful validation restores H2 session query timeout before pool return`(originalMillis: Int) = withDatabase { url, _ ->
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = url
            username = "sa"
            maximumPoolSize = 1
        }).use { pool ->
            val originalSession = pool.connection.use { connection ->
                connection.prepareStatement("SET QUERY_TIMEOUT ?").use {
                    it.setInt(1, originalMillis)
                    it.execute()
                }
                sessionId(connection)
            }
            assertEquals(ValidationStatus.PASS, validate(H2Adapter(pool)).status)
            pool.connection.use { connection ->
                assertEquals(originalSession, sessionId(connection))
                connection.createStatement().use { statement ->
                    statement.executeQuery(
                        "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'QUERY_TIMEOUT'"
                    ).use { rows ->
                        assertTrue(rows.next())
                        assertEquals(originalMillis, rows.getInt(1))
                    }
                    assertEquals((originalMillis + 999) / 1_000, statement.queryTimeout)
                }
            }
        }
    }

    @Test
    fun `slow database version metadata exhausts budget during admission`() = withDatabase { _, source ->
        val probe = DriverProbe(source, Fault.SLOW_METADATA)
        val adapter = H2Adapter(probe)
        val timeout = RunBudget(timeout = Duration.ofMillis(750))

        assertEquals("TIMEOUT", assertFailsWith<ValidationException> { adapter.open(request.copy(budget = timeout)) }.code)
        assertEquals(1, probe.metadataCalls)
        assertEquals(0, probe.metricExecutions)
        assertTrue(probe.physical.isClosed)
        assertEquals(ValidationStatus.PASS, validate(H2Adapter(source)).status)
    }

    @Test
    fun `driver timeout while preparing execution is reported and the next rule is skipped`() = withDatabase { _, source ->
        val probe = DriverProbe(source, Fault.START_TIMEOUT)
        val adapter = H2Adapter(probe, discardConnection = { probe.evict() })

        val report = validate(adapter)
        assertEquals(ValidationStatus.ERROR, report.status)
        assertEquals("CANCEL_UNCONFIRMED", report.executionErrorCode)
        assertEquals(listOf(ValidationStatus.ERROR, ValidationStatus.SKIPPED), report.results.map { it.status })
        assertEquals("CANCEL_UNCONFIRMED", report.results.first().code)
        assertTrue(report.budgetEvidence.orEmpty().contains("Cooperative JDBC"))
        assertEquals(1, probe.cancelCalls)
        assertEquals(0, probe.metricExecutions)
        assertEquals(1, probe.evictions)
        assertFalse(probe.returned)
        assertEquals(ValidationStatus.PASS, validate(H2Adapter(source)).status)
    }

    @Test
    fun `recoverable metadata failure uses the connection error code and evicts the lease`() = withDatabase { _, source ->
        val probe = DriverProbe(source, Fault.METADATA_CONNECTION)
        val adapter = H2Adapter(probe, discardConnection = { probe.evict() })

        val report = validate(adapter)
        assertEquals(ValidationStatus.ERROR, report.status)
        assertEquals("CONNECTION_ERROR", report.executionErrorCode)
        assertEquals(listOf(ValidationStatus.SKIPPED, ValidationStatus.SKIPPED), report.results.map { it.status })
        assertEquals(1, probe.evictions)
        assertFalse(probe.returned)
        assertEquals(ValidationStatus.PASS, validate(H2Adapter(source)).status)
    }

    @Test
    fun `slow fetch requests cancellation without a later fetch and evicts the Hikari physical session`() = withDatabase { url, _ ->
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = url
            username = "sa"
            maximumPoolSize = 1
        }).use { pool ->
            val probe = DriverProbe(pool, Fault.SLOW_FETCH)
            val adapter = H2Adapter(probe, discardConnection = { probe.evict(pool::evictConnection) })

            adapter.open(request).use { context ->
                val query = context.compile(PlanOperation(rule, request))
                context.start(query, RemainingBudget(30_000, 30)).use { handle ->
                    val error = assertFailsWith<ValidationException> {
                        handle.awaitOutcome(RemainingBudget(750, 10))
                    }
                    assertEquals("CANCEL_UNCONFIRMED", error.code)
                    assertEquals(TerminalStatus.UNKNOWN, handle.terminalStatus())
                    handle.requestCancel()
                }
            }

            assertEquals(1, probe.metricExecutions)
            assertEquals(1, probe.fetchCalls)
            assertEquals(1, probe.cellReads)
            assertEquals(1, probe.cancelCalls)
            assertEquals(1, probe.evictions)
            assertFalse(probe.returned)
            assertEquals(ValidationStatus.PASS, validate(H2Adapter(pool)).status)
            pool.connection.use { assertTrue(probe.sessionId != sessionId(it)) }
        }
    }

    @Test
    fun `failed eviction reports resource error and does not close the damaged lease normally`() = withDatabase { _, source ->
        val probe = DriverProbe(source, Fault.START_TIMEOUT)
        val adapter = H2Adapter(probe, discardConnection = { throw SQLRecoverableException("Fixture eviction failure") })

        try {
            val report = validate(adapter)
            assertEquals(ValidationStatus.ERROR, report.status)
            assertEquals("RESOURCE_ERROR", report.executionErrorCode)
            assertEquals("CANCEL_UNCONFIRMED", report.results.first().code)
            assertEquals(ValidationStatus.SKIPPED, report.results.last().status)
            assertFalse(probe.returned)
            assertFalse(probe.physical.isClosed)
        } finally {
            probe.physical.close()
        }
        assertEquals(ValidationStatus.PASS, validate(H2Adapter(source)).status)
    }

    private fun validate(adapter: DataPlatformAdapter, budget: RunBudget = RunBudget()): ValidationReport =
        Validator(DataSourceRegistry.of("local" to adapter), RuleRegistry.of(BuiltInRules.providers()),
            StaticConfigSource(ConfigSnapshot(listOf(suite), "fixture")))
            .validate(ValidationRequest("deadline", budget = budget))

    private fun withDatabase(test: (String, DataSource) -> Unit) {
        val url = "jdbc:h2:mem:execution_${UUID.randomUUID()};DATABASE_TO_LOWER=TRUE"
        val source = FixtureDataSource(url, "sa", "")
        source.connection.use { anchor ->
            anchor.createStatement().use {
                it.executeUpdate("CREATE TABLE measurements(id INT)")
                it.executeUpdate("INSERT INTO measurements VALUES (1)")
            }
            test(url, source)
        }
    }

    private enum class Fault { SLOW_METADATA, METADATA_CONNECTION, START_TIMEOUT, SLOW_FETCH }

    private class DriverProbe(private val source: DataSource, private val fault: Fault) : DataSource by source {
        lateinit var physical: Connection
        var metadataCalls = 0
        var metricExecutions = 0
        var fetchCalls = 0
        var cellReads = 0
        var cancelCalls = 0
        var evictions = 0
        var returned = false
        var sessionId: Int? = null

        override fun getConnection(): Connection {
            physical = source.connection
            if (fault == Fault.SLOW_FETCH) sessionId = sessionId(physical)
            return intercept(physical) { method, args, call ->
                when {
                    method.name == "close" -> {
                        returned = true
                        call()
                    }
                    method.name == "getMetaData" -> versionProbe(call() as DatabaseMetaData)
                    method.name == "prepareStatement" && (args[0] as String).contains("COUNT(") ->
                        metricProbe(call() as PreparedStatement)
                    else -> call()
                }
            }
        }

        fun evict(remove: (Connection) -> Unit = { it.close() }) {
            evictions++
            remove(physical)
        }

        private fun versionProbe(metadata: DatabaseMetaData): DatabaseMetaData = intercept(metadata) { method, _, call ->
            if (method.name == "getDatabaseProductVersion") {
                metadataCalls++
                if (fault == Fault.SLOW_METADATA) Thread.sleep(1_000)
                if (fault == Fault.METADATA_CONNECTION) throw SQLRecoverableException("Fixture metadata network failure")
            }
            call()
        }

        private fun metricProbe(statement: PreparedStatement): PreparedStatement = intercept(statement) { method, _, call ->
            when (method.name) {
                "setQueryTimeout" -> {
                    if (fault == Fault.START_TIMEOUT) throw SQLTimeoutException("Fixture driver prepare timeout")
                    call()
                }
                "executeQuery" -> {
                    metricExecutions++
                    fetchProbe(call() as ResultSet)
                }
                "cancel" -> {
                    cancelCalls++
                    call()
                }
                else -> call()
            }
        }

        private fun fetchProbe(result: ResultSet): ResultSet = intercept(result) { method, _, call ->
            if (method.name == "next") fetchCalls++
            if (method.name == "getObject") {
                cellReads++
                if (fault == Fault.SLOW_FETCH && cellReads == 1) Thread.sleep(1_000)
            }
            call()
        }
    }
}

private fun sessionId(connection: Connection): Int = connection.createStatement().use { statement ->
    statement.executeQuery("CALL SESSION_ID()").use { rows ->
        check(rows.next())
        rows.getInt(1)
    }
}

private inline fun <reified T : Any> intercept(
    target: T,
    crossinline handler: (Method, Array<out Any?>, () -> Any?) -> Any?,
): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
    val arguments = args ?: emptyArray()
    handler(method, arguments) {
        try {
            method.invoke(target, *arguments)
        } catch (exception: InvocationTargetException) {
            throw exception.targetException
        }
    }
} as T
