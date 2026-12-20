package io.github.kdataexpectations.demo

import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.h2.H2Adapter
import io.github.kdataexpectations.sql.BuiltInRules
import io.github.kdataexpectations.yaml.YamlFileConfigSource
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class ExternalProviderTest {
    @Test
    fun `custom YAML rule plans a parameterized native metric in real H2`() {
        val source = JdbcDataSource().apply {
            setURL("jdbc:h2:mem:custom_${UUID.randomUUID()};DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
            user = "sa"
        }
        val path = Files.createTempFile("custom-expectation-", ".yaml")
        try {
            source.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("CREATE TABLE readings (metric_value INTEGER)")
                    it.execute("INSERT INTO readings VALUES (100), (120), (140)")
                }
            }
            val provider = object : RuleProvider {
                override val type = "high_metric_count"
                override fun validate(rule: RuleSpec) {
                    require(rule.options["threshold"] is Number)
                }
                override fun plan(rule: RuleSpec, request: ExecutionRequest): PlanOperation =
                    PlanOperation(rule, request, NativeQueryPlan(
                        platform = "h2",
                        sql = "SELECT COUNT(*) AS violations FROM readings WHERE metric_value > ?",
                        bind = emptyList(),
                        effectiveTarget = "public.readings",
                        boundValues = listOf(BoundValue(rule.options.getValue("threshold"))),
                    ))
                override fun evaluate(rule: RuleSpec, result: QueryResult): RuleOutcome =
                    RuleOutcome(violations = (result.rows.single().getValue("violations") as Number).toLong())
            }

            fun configuration(threshold: Int) = """
                schemaVersion: 1
                suites:
                  - id: custom
                    dataSource: local
                    consistency: statement
                    dataset:
                      relation: {schema: public, name: readings}
                    checks:
                      - id: high
                        type: high_metric_count
                        threshold: $threshold
            """.trimIndent()

            Files.writeString(path, configuration(110))
            val validator = Validator(
                DataSourceRegistry.of("local" to H2Adapter(source, allowNativeSql = true)),
                RuleRegistry.of(BuiltInRules.providers() + provider),
                YamlFileConfigSource(path),
            )
            val before = validator.validate(ValidationRequest("custom"))
            assertEquals(ValidationStatus.FAIL, before.status, before.toString())
            assertEquals(2, before.results.single().violations)
            assertEquals("CUSTOM", before.results.single().scopeApplication)
            assertEquals("public.readings", before.results.single().effectiveTarget)

            Files.writeString(path, configuration(150))
            val after = validator.validate(ValidationRequest("custom"))
            assertEquals(ValidationStatus.PASS, after.status)
            assertNotEquals(before.configHash, after.configHash)

            val denied = Validator(
                DataSourceRegistry.of("local" to H2Adapter(source)),
                RuleRegistry.of(BuiltInRules.providers() + provider),
                YamlFileConfigSource(path),
            ).validate(ValidationRequest("custom"))
            assertEquals(ValidationStatus.ERROR, denied.status)
        } finally {
            Files.deleteIfExists(path)
            source.connection.use { it.createStatement().use { statement -> statement.execute("SHUTDOWN") } }
        }
    }

    @Test
    fun `reload adds a native rule and rejects statically invalid scope without replacing active config`() {
        val source = JdbcDataSource().apply {
            setURL("jdbc:h2:mem:reload_${UUID.randomUUID()};DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
            user = "sa"
        }
        val file = Files.createTempFile("add-rule-", ".yaml")
        try {
            source.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("CREATE TABLE readings (metric_value INTEGER, observed_at TIMESTAMP)")
                    it.execute("INSERT INTO readings VALUES (1, TIMESTAMP '2026-01-01 00:00:00')")
                }
            }
            val initial = """
                schemaVersion: 1
                suites:
                  - id: test
                    dataSource: local
                    consistency: statement
                    dataset:
                      relation: {schema: public, name: readings}
                    checks:
                      - id: count
                        type: row_count_between
                        min: 1
            """.trimIndent()
            Files.writeString(file, initial)
            val validator = Validator(
                DataSourceRegistry.of("local" to H2Adapter(source, allowNativeSql = true)),
                RuleRegistry.of(BuiltInRules.providers()),
                YamlFileConfigSource(file),
            )
            val before = validator.validate(ValidationRequest("test"))
            assertEquals(ValidationStatus.PASS, before.status)
            val extended = initial + "\n" + """
                      - id: custom
                        type: unexpected_rows
                        platform: h2
                        effectiveTarget: public.readings
                        sql: SELECT metric_value FROM readings WHERE metric_value > 0
            """.trimIndent().prependIndent("      ")
            Files.writeString(file, extended)
            val after = validator.validate(ValidationRequest("test"))
            assertEquals(ValidationStatus.FAIL, after.status, after.toString())
            assertEquals(2, after.results.size)
            assertNotEquals(before.configHash, after.configHash)
            val invalid = extended
                .replace("type: unexpected_rows", "type: required_time_buckets")
                .replace("platform: h2", "timestampColumn: observed_at")
                .replace("effectiveTarget: public.readings", "bucket: hour")
                .replace("        sql: SELECT metric_value FROM readings WHERE metric_value > 0", "")
            Files.writeString(file, invalid)
            val stale = validator.validate(ValidationRequest("test"))
            assertEquals(ValidationStatus.ERROR, stale.status)
            assertTrue(stale.configStale)
            assertEquals(after.configHash, stale.configHash)
            assertEquals(2, stale.results.size)
            Files.writeString(file, initial)
            assertEquals(ValidationStatus.PASS, validator.validate(ValidationRequest("test")).status)
        } finally {
            Files.deleteIfExists(file)
            source.connection.use { it.createStatement().use { statement -> statement.execute("SHUTDOWN") } }
        }
    }
}
