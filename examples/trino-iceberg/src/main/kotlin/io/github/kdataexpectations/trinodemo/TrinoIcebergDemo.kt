package io.github.kdataexpectations.trinodemo

import io.github.kdataexpectations.core.ConsistencyMode
import io.github.kdataexpectations.core.DataSourceRegistry
import io.github.kdataexpectations.core.RuleRegistry
import io.github.kdataexpectations.core.StaticConfigSource
import io.github.kdataexpectations.core.ValidationReport
import io.github.kdataexpectations.core.ValidationRequest
import io.github.kdataexpectations.core.ValidationStatus
import io.github.kdataexpectations.core.Validator
import io.github.kdataexpectations.sql.BuiltInRules
import io.github.kdataexpectations.trino.TrinoAdapter
import io.github.kdataexpectations.trino.TrinoQueryStatusObserver
import io.github.kdataexpectations.yaml.YamlConfigParser
import io.github.kdataexpectations.yaml.YamlFileConfigSource
import io.trino.jdbc.TrinoDataSource
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant

fun main(args: Array<String>) {
    val command = args.firstOrNull() ?: "valid"
    require(command in setOf("seed", "valid", "invalid") && args.size <= (if (command == "seed") 1 else 2)) {
        "Usage: trino-iceberg [seed | valid [config.yaml] | invalid [config.yaml]]"
    }
    val port = System.getenv("TRINO_DEMO_PORT")?.toIntOrNull()?.takeIf { it in 1..65535 }
        ?: error("Set TRINO_DEMO_PORT to the port of the local Compose Trino service")
    val url = "jdbc:trino://127.0.0.1:$port?timezone=UTC"
    val dataSource = TrinoDataSource().apply {
        setUrl(url)
        setUser(if (command == "seed") "fixture_admin" else "fixture_reader")
    }
    if (command == "seed") {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE SCHEMA IF NOT EXISTS iceberg.trino_iceberg_demo")
                statement.execute(resource("observations.sql").decodeToString())
            }
        }
        println("Fixture ready at iceberg.trino_iceberg_demo.observations")
        return
    }

    val configuration = args.getOrNull(1)?.let { YamlFileConfigSource(Path.of(it)) }
        ?: StaticConfigSource(YamlConfigParser.parse(resource("expectations.yaml")))
    val adapter = TrinoAdapter(
        dataSource,
        allowNativeSql = true,
        queryObserver = { query ->
            println("Query ${query.queryId}: ${query.terminalStatus}, inputBytes=${query.physicalInputBytes}, " +
                "processedRows=${query.processedRows}")
        },
        terminalObserver = TrinoQueryStatusObserver(dataSource),
    )
    val validator = Validator(
        DataSourceRegistry.of("iceberg-demo" to adapter),
        RuleRegistry.of(BuiltInRules.providers()),
        configuration,
    )
    val day = if (command == "valid") "01" else "02"
    val end = Instant.parse("2026-01-${day}T04:00:00Z")
    val window = mapOf("windowStart" to end.minusSeconds(3600), "windowEnd" to end)
    val snapshot = validator.validate(ValidationRequest("snapshot-observations", window, end))
    val statement = validator.validate(ValidationRequest("statement-observations", window, end))
    listOf(snapshot, statement).forEach(::printReport)
    check(snapshot.consistency?.mode == ConsistencyMode.SNAPSHOT && statement.consistency?.mode == ConsistencyMode.STATEMENT)
    val failingIds = if (command == "invalid") setOf("amount-range", "rolling-change", "unexpected-value") else emptySet()
    val comparisons = snapshot.results + statement.results
    check(snapshot.results.map { it.id } == listOf("row-count", "freshness", "amount-range", "rolling-change"))
    check(statement.results.map { it.id } == listOf("query-row-count", "unexpected-value"))
    check(listOf(snapshot, statement).all { it.status != ValidationStatus.ERROR })
    check(comparisons.all { result ->
        if (result.id in failingIds) result.status == ValidationStatus.FAIL && result.violations == 1L
        else result.status == ValidationStatus.PASS && result.violations == 0L
    }) { "Rule results differ from the $command fixture" }
    val deviation = snapshot.results.single { it.id == "rolling-change" }.observed["maxDeviationPercent"]
    check(deviation is BigDecimal && deviation.compareTo(BigDecimal(if (command == "invalid") 40 else 1)) == 0)
    val native = statement.results.single { it.id == "unexpected-value" }
    if (command == "invalid") {
        val sample = native.samples.single()
        val amount = sample["metric_value"]
        check(sample.keys == setOf("series_id", "metric_value") && sample["series_id"] == "invalid" &&
            amount is BigDecimal && amount.compareTo(BigDecimal(140)) == 0)
    } else check(native.samples.isEmpty())
}

private fun printReport(report: ValidationReport) {
    println("${report.suiteId}: ${report.status} [${report.platform} ${report.platformVersion}]")
    report.consistency?.let { println("  ${it.mode}: ${it.details}") }
    report.budgetEvidence?.let { println("  $it") }
    report.configError?.let { println("  configuration: $it") }
    report.executionError?.let { println("  execution ${report.executionErrorCode}: $it") }
    report.results.forEach { rule ->
        println("  ${rule.id}: ${rule.status}, violations=${rule.violations}, queryIds=${rule.executionIds}, " +
            "observed=${rule.observed}, samples=${rule.samples}, code=${rule.code}, reason=${rule.reason}")
    }
}

private fun resource(name: String): ByteArray = checkNotNull(
    object {}.javaClass.getResourceAsStream("/$name"),
) { "Missing bundled sample resource $name" }.use { it.readBytes() }
