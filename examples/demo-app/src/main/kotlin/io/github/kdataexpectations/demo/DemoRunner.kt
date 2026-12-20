package io.github.kdataexpectations.demo

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import io.github.kdataexpectations.core.ValidationReport
import io.github.kdataexpectations.core.ValidationRequest
import io.github.kdataexpectations.core.ValidationStatus
import io.github.kdataexpectations.core.Validator
import io.github.kdataexpectations.yaml.YamlConfigParser
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.time.Instant

@Component
internal class DemoRunner(private val runtime: DemoRuntime, private val validator: Validator) {
    private val referenceTime = Instant.parse("2026-01-01T04:00:00Z")
    private val windowStart = Instant.parse("2026-01-01T03:00:00Z")
    private val windowEnd = Instant.parse("2026-01-01T04:00:00Z")

    fun run(): Int {
        val reports = when (runtime.scenario) {
            "reload" -> reloadScenario()
            "invalid-config" -> invalidConfigScenario()
            else -> afterLoadReports()
        }
        printReports(reports)
        runtime.reportPath?.let { path ->
            path.toAbsolutePath().parent?.let(Files::createDirectories)
            val mapper = ObjectMapper().registerModule(JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            mapper.writerWithDefaultPrettyPrinter().writeValue(
                path.toFile(), mapOf("scenario" to runtime.scenario, "reports" to reports),
            )
        }

        if (runtime.strict && reports.any { it.status != ValidationStatus.PASS }) return 2
        if (reports.any { it.status == ValidationStatus.ERROR } && runtime.scenario != "invalid-config") return 1
        return 0
    }

    private fun afterLoadReports(): List<ValidationReport> {
        // The seeder's transaction has committed before Spring creates this runner.
        val snapshot = YamlConfigParser.parse(Files.readAllBytes(runtime.configPath))
        return snapshot.suites.map { suite ->
            validateAfterLoad(suite.id, suite.parameters.keys)
        }.also {
            if (runtime.verifyFixtures) verifyGolden(runtime.scenario, it)
        }
    }

    private fun validateAfterLoad(suiteId: String, parameters: Set<String>): ValidationReport =
        validator.validate(request(suiteId, parameters))

    private fun validateScheduled(suiteId: String, parameters: Set<String>): ValidationReport =
        validator.validate(request(suiteId, parameters))

    private fun request(suiteId: String, parameterNames: Set<String>) = ValidationRequest(
        suiteId,
        parameterNames.associateWith { name ->
            when (name) {
                "windowStart" -> windowStart
                "windowEnd" -> windowEnd
                else -> throw IllegalArgumentException("Demo has no value for parameter $name")
            }
        },
        referenceTime,
    )

    private fun reloadScenario(): List<ValidationReport> {
        val original = Files.readString(runtime.configPath)
        val before = validateAfterLoad("daily", windowParameters)
        check(rule(before, "moving-average-deviation").status == ValidationStatus.WARN) {
            "Reload fixture must detect initial 20% deviation"
        }
        try {
            val changed = original.replace("thresholdPercent: 20", "thresholdPercent: 25")
            check(changed != original) { "Reload scenario expects thresholdPercent: 20" }
            Files.writeString(runtime.configPath, changed)
            val after = validateScheduled("daily", windowParameters)
            check(before.configHash != after.configHash && after.configError == null)
            check(rule(after, "moving-average-deviation").status == ValidationStatus.PASS)
            return listOf(before, after)
        } finally {
            Files.writeString(runtime.configPath, original)
        }
    }

    private fun invalidConfigScenario(): List<ValidationReport> {
        val original = Files.readString(runtime.configPath)
        val first = validateAfterLoad("daily", windowParameters)
        check(first.status == ValidationStatus.PASS)
        try {
            Files.writeString(runtime.configPath, "schemaVersion: [")
            val stale = validateScheduled("daily", windowParameters)
            check(stale.status == ValidationStatus.ERROR && stale.configStale && stale.configHash == first.configHash)
            check(stale.configError != null && stale.results.map { it.status } == first.results.map { it.status })
            Files.writeString(runtime.configPath, original)
            val recovered = validateScheduled("daily", windowParameters)
            check(recovered.status == ValidationStatus.PASS && recovered.configError == null && recovered.configHash == first.configHash)
            return listOf(first, stale, recovered)
        } finally {
            Files.writeString(runtime.configPath, original)
        }
    }

    private fun rule(report: ValidationReport, id: String) = report.results.single { it.id == id }

    private fun verifyGolden(scenario: String, reports: List<ValidationReport>) {
        val expected = resource("scenarios/expected-results.csv").lineSequence().drop(1).filter { it.isNotBlank() }
            .map { it.split(',') }.filter { it[0] == scenario }.toList()
        val actual = reports.flatMap { report -> report.results.map { result -> (report.suiteId to result.id) to result } }.toMap()
        check(actual.size == expected.size) { "Fixture check count mismatch" }
        for (row in expected) {
            val key = row[1] to row[2]
            val result = actual[key] ?: error("Missing fixture result $key")
            check(result.status.name == row[3] && result.violations == row[4].toLong()) {
                "$key expected ${row[3]}/${row[4]}, got ${result.status}/${result.violations} (${result.reason}, ${result.code})"
            }
            if (row[5].isNotEmpty()) check(result.reason == row[5]) {
                "$key expected reason ${row[5]}, got ${result.reason}"
            }
        }
        val expectedMetrics = resource("scenarios/expected-metrics.csv").lineSequence().drop(1)
            .filter { it.isNotBlank() }.map { it.split(',') }.filter { it[0] == scenario }
        for (row in expectedMetrics) {
            val key = row[1] to row[2]
            val observed = actual[key]?.observed?.get(row[3])
            check(observed is Number && observed.toString().toBigDecimal().compareTo(row[4].toBigDecimal()) == 0) {
                "$key metric ${row[3]} expected ${row[4]}, got $observed"
            }
        }
        check(reports.all { it.platform == runtime.platform && !it.configHash.isNullOrBlank() && it.executionError == null })
    }

    private fun printReports(reports: List<ValidationReport>) = reports.forEach { report ->
        println("${report.suiteId}: ${report.status} [${report.platform}, config=${report.configHash}]")
        report.configError?.let { println("  configuration: $it") }
        report.results.forEach { result ->
            println("  ${result.id}: ${result.status}; violations=${result.violations}; observed=${result.observed}; reason=${result.reason ?: "-"}")
        }
    }

    companion object {
        private val windowParameters = setOf("windowStart", "windowEnd")
    }
}
