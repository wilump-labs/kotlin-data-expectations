package io.github.kdataexpectations.demo

import io.github.kdataexpectations.core.DataSourceRegistry
import io.github.kdataexpectations.core.RuleRegistry
import io.github.kdataexpectations.core.ValidationRequest
import io.github.kdataexpectations.core.ValidationStatus
import io.github.kdataexpectations.core.Validator
import io.github.kdataexpectations.h2.H2Adapter
import io.github.kdataexpectations.sql.BuiltInRules
import io.github.kdataexpectations.yaml.YamlFileConfigSource
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StaticConfigReloadTest {
    @Test
    fun `a static error in another suite prevents publishing the entire YAML candidate`(@TempDir directory: Path) {
        val path = directory.resolve("expectations.yaml")
        val source = JdbcDataSource().apply {
            setURL("jdbc:h2:mem:static_reload_${UUID.randomUUID()};DATABASE_TO_LOWER=TRUE")
            user = "sa"
        }
        source.connection.use { keeper ->
            keeper.createStatement().use { statement ->
                statement.execute("CREATE TABLE readings (id INTEGER)")
                statement.execute("INSERT INTO readings VALUES (1)")
            }
            val adapter = H2Adapter(source)
            val validator = Validator(
                DataSourceRegistry.of("local" to adapter),
                RuleRegistry.of(BuiltInRules.providers()),
                YamlFileConfigSource(path),
            )
            val request = ValidationRequest("active")
            val initial = configuration(1)
            Files.writeString(path, initial)
            val active = validator.validate(request)
            assertEquals(ValidationStatus.PASS, active.status, active.toString())
            assertNotNull(active.configHash)

            val count = """
                - id: count
                  type: row_count_between
                  min: 1
            """.trimIndent()
            fun native(platform: String) = """
                - id: native
                  type: unexpected_rows
                  platform: $platform
                  effectiveTarget: public.readings
                  sql: SELECT id FROM readings WHERE id = 2
            """.trimIndent()

            val rejected = listOf(
                "Unknown data source" to configuration(2, count, source = "missing"),
                "Unknown rule type" to configuration(2, count.replace("row_count_between", "unknown")),
                "min must not exceed max" to configuration(2, "$count\n  max: 0"),
                "Duplicate check id" to configuration(2, "$count\n$count"),
                "Native rule platform mismatch" to configuration(2, native("mysql")),
                "Native SQL is not enabled" to configuration(2, native("h2")),
                "Time buckets require an explicit suite scope" to configuration(2, """
                    - id: buckets
                      type: required_time_buckets
                      timestampColumn: observed_at
                      bucket: hour
                """.trimIndent()),
            )
            for ((expectedError, candidate) in rejected) {
                Files.writeString(path, candidate)
                val stale = validator.validate(request)
                assertEquals(ValidationStatus.ERROR, stale.status, expectedError)
                assertTrue(stale.configStale, expectedError)
                assertContains(assertNotNull(stale.configError), expectedError)
                assertEquals(active.configHash, stale.configHash)
                assertNull(stale.executionError)
                assertEquals(active.results.single().observed, stale.results.single().observed)
                assertEquals(ValidationStatus.PASS, stale.results.single().status)
            }

            Files.writeString(path, configuration(2, count))
            val updated = validator.validate(request)
            assertEquals(ValidationStatus.FAIL, updated.status)
            assertNotEquals(active.configHash, updated.configHash)
            assertNull(updated.configError)
            assertEquals(1L, updated.results.single().violations)
        }
    }

    private fun configuration(minimum: Int, secondaryCheck: String? = null, source: String = "local"): String {
        val active = """
            schemaVersion: 1
            suites:
              - id: active
                dataSource: local
                dataset:
                  relation: {schema: public, name: readings}
                checks:
                  - id: count
                    type: row_count_between
                    min: $minimum
        """.trimIndent()
        if (secondaryCheck == null) return active
        val secondary = """
            - id: secondary
              dataSource: $source
              consistency: statement
              dataset:
                relation: {schema: public, name: readings}
              checks:
        """.trimIndent()
        return "$active\n${secondary.prependIndent("  ")}\n${secondaryCheck.prependIndent("      ")}"
    }
}
