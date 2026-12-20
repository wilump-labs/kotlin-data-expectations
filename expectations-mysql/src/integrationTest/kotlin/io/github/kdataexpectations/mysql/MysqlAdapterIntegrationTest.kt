package io.github.kdataexpectations.mysql

import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.testkit.Conformance
import io.github.kdataexpectations.testkit.FixtureDataSource
import io.github.kdataexpectations.testkit.MetricBatching
import io.github.kdataexpectations.testkit.TemporalConformance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.SQLException
import kotlin.test.assertFailsWith

class MysqlAdapterIntegrationTest {
    private class TestMysql(image: String) : MySQLContainer<TestMysql>(DockerImageName.parse(image))

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["mysql:8.0.43", "mysql:8.4.4"])
    fun `MySQL server executes the shared validation contract`(image: String) {
        TestMysql(image).withDatabaseName("expectations").withUsername("root")
            .withPassword("fixture-root-password").withEnv("MYSQL_ROOT_HOST", "%").use { container ->
                container.start()
                val separator = if (container.jdbcUrl.contains('?')) "&" else "?"
                val url = container.jdbcUrl + separator + "connectionTimeZone=UTC&allowMultiQueries=false&useSSL=false&allowPublicKeyRetrieval=true"
                val writer = FixtureDataSource(url, "root", container.password)
                Conformance.seed(writer, mysql = true)
                writer.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeUpdate("CREATE USER 'validator'@'%' IDENTIFIED BY 'fixture-read-only'")
                        statement.executeUpdate("GRANT SELECT ON expectations.* TO 'validator'@'%'")
                    }
                }
                val reader = FixtureDataSource(url, "validator", "fixture-read-only")
                val adapter = MysqlAdapter(reader, allowNativeSql = true)
                Conformance.verifyStandard(adapter, "expectations")
                Conformance.verifyTimeSeries(adapter, "expectations")
                Conformance.verifyBuckets(adapter, "expectations")
                TemporalConformance.verify(adapter, writer, "expectations", mysql = true)
                Conformance.verifyNative(adapter, "expectations", "mysql")
                Conformance.verifyCustomProvider(adapter, MysqlAdapter(reader), "expectations", "mysql")
                Conformance.verifyAliasAndPrecision(adapter, writer, "expectations", mysql = true)
                Conformance.verifySamples(adapter, "expectations", "mysql")
                Conformance.verifyRelationBoundary(adapter, "expectations", mysql = true)
                Conformance.verifySnapshot(adapter, writer, "expectations")
                verifyDdlLock(adapter, writer)
                Conformance.verifySnapshotSamples(adapter, writer, "expectations", mysql = true)
                Conformance.verifyAnomalyEdges(adapter, writer, "expectations", mysql = true)
                Conformance.verifyRuleMatrix(adapter, writer, "expectations", mysql = true)
                Conformance.verifyExecutionBoundary(adapter, "expectations")
                Conformance.verifyPerformance(adapter, writer, "expectations", mysql = true)
                MetricBatching.verify(adapter, writer, "expectations")
                Conformance.verifyDeadline(adapter, "expectations", "mysql")
                verifyConnectionLoss(reader, writer)
                verifyCancellation(reader, writer)
                assertFailsWith<SQLException> {
                    reader.connection.use { connection ->
                        connection.createStatement().use { it.executeUpdate("DELETE FROM measurements") }
                    }
                }
            }
    }

    private fun verifyDdlLock(adapter: MysqlAdapter, writer: FixtureDataSource) {
        writer.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE ddl_guard (metric INT) ENGINE=InnoDB")
                statement.execute("INSERT INTO ddl_guard VALUES (1)")
            }
        }
        val rule = RuleSpec("count", "row_count_between", mapOf("min" to 1, "max" to 1))
        val suite = SuiteSpec("ddl", "fixture", DatasetRef.Relation(RelationRef("ddl_guard", "expectations")), listOf(rule))
        val request = ExecutionRequest(suite, null, emptyMap(), java.time.Instant.EPOCH, RunBudget())
        val budget = RemainingBudget(30_000, 30)
        try {
            adapter.open(request).use { context ->
                context.start(context.compile(PlanOperation(rule, request)), budget).use { it.awaitOutcome(budget) }
                writer.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute("SET SESSION lock_wait_timeout = 1")
                        val error = assertFailsWith<SQLException> {
                            statement.execute("ALTER TABLE ddl_guard ADD COLUMN extra INT")
                        }
                        kotlin.test.assertEquals(1205, error.errorCode)
                    }
                }
                context.start(context.compile(PlanOperation(rule, request)), budget).use { it.awaitOutcome(budget) }
            }
        } finally {
            writer.connection.use { connection ->
                connection.createStatement().use { it.execute("DROP TABLE ddl_guard") }
            }
        }
    }
}
