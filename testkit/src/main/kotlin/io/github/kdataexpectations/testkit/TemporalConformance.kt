package io.github.kdataexpectations.testkit

import io.github.kdataexpectations.core.DataPlatformAdapter
import io.github.kdataexpectations.core.DatasetRef
import io.github.kdataexpectations.core.ParameterType
import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.RuleSpec
import io.github.kdataexpectations.core.ScopeSpec
import io.github.kdataexpectations.core.SuiteSpec
import io.github.kdataexpectations.core.ValidationStatus
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit.HOURS
import java.time.temporal.ChronoUnit.MICROS
import java.util.Calendar
import java.util.TimeZone
import javax.sql.DataSource

/** Exercises the shared SQL time-bucket contract through each driver's native temporal types. */
object TemporalConformance {
    private val zone = ZoneId.of("America/New_York")
    private val springStart = Instant.parse("2025-03-09T05:00:00Z")
    private val springEnd = Instant.parse("2025-03-10T04:00:00Z")
    private val fallStart = Instant.parse("2025-11-02T04:00:00Z")
    private val fallEnd = Instant.parse("2025-11-03T05:00:00Z")
    private val firstRepeatedHour = Instant.parse("2025-11-02T05:00:00Z")
    private val secondRepeatedHour = Instant.parse("2025-11-02T06:00:00Z")

    fun verify(adapter: DataPlatformAdapter, writer: DataSource, schema: String, mysql: Boolean) {
        seed(writer, mysql)
        for (column in listOf("utc_local", "absolute_time")) {
            val suite = SuiteSpec(
                "dst-boundaries", "fixture", DatasetRef.Relation(RelationRef("dst_observations", schema)), emptyList(),
                ScopeSpec(column, "from", "until", zone.id),
                mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT),
            )
            verifyWindow(adapter, suite, springStart, springEnd, rows = 23, hours = 23, missing = 0, day = true)
            verifyWindow(adapter, suite, fallStart, fallEnd, rows = 24, hours = 25, missing = 1, day = true)
            verifyWindow(adapter, suite, firstRepeatedHour, secondRepeatedHour, rows = 1, hours = 1, missing = 0)
            verifyWindow(adapter, suite, secondRepeatedHour, secondRepeatedHour.plus(1, HOURS), rows = 0, hours = 1, missing = 1)

            val edge = fallEnd.minus(1, MICROS)
            val utcLocal = LocalDateTime.ofInstant(edge, ZoneOffset.UTC)
            val bound = if (column == "utc_local") utcLocal else edge
            val wrongType = if (column == "utc_local") edge else utcLocal
            val width = suite.copy(rules = listOf(
                exactCount(1),
                RuleSpec("exact", "values_between", mapOf("column" to column, "min" to bound, "max" to bound)),
                RuleSpec("type", "values_between", mapOf("column" to column, "min" to wrongType)),
                RuleSpec("sample", "values_between", mapOf("column" to column, "max" to bound, "upperInclusive" to false),
                    sampleLimit = 1, sampleColumns = listOf(column)),
            ))
            val precise = Conformance.validate(adapter, width, scope(edge, fallEnd))
            val results = precise.results.associateBy { it.id }
            check(results.getValue("rows").let { it.status == ValidationStatus.PASS && it.targetCount == 1L }) { precise }
            check(results.getValue("exact").status == ValidationStatus.PASS) { precise }
            check(results.getValue("type").let { it.status == ValidationStatus.ERROR && it.code == "UNSUPPORTED_CAPABILITY" }) { precise }
            check(results.getValue("sample").let {
                it.status == ValidationStatus.FAIL && it.violations == 1L && it.samples == listOf(mapOf(column to bound))
            }) { precise }

            val subMicrosecond = Conformance.validate(adapter, width, scope(edge.plusNanos(1), fallEnd))
            check(subMicrosecond.status == ValidationStatus.ERROR && subMicrosecond.executionErrorCode == "INVALID_PARAMETERS") {
                subMicrosecond
            }
        }

        if (!mysql) {
            val highPrecisionScope = SuiteSpec(
                "dst-precision", "fixture", DatasetRef.Relation(RelationRef("dst_observations", schema)),
                listOf(exactCount(0)), ScopeSpec("nanos_time", "from", "until", zone.id),
                mapOf("from" to ParameterType.INSTANT, "until" to ParameterType.INSTANT),
            )
            val report = Conformance.validate(adapter, highPrecisionScope, scope(fallStart, fallEnd))
            val result = report.results.single()
            check(result.status == ValidationStatus.ERROR && result.code == "UNSUPPORTED_CAPABILITY") { report }
        }
    }

    private fun seed(writer: DataSource, mysql: Boolean) {
        val localType = if (mysql) "DATETIME(6)" else "TIMESTAMP(6)"
        val absoluteType = if (mysql) "TIMESTAMP(6)" else "TIMESTAMP(6) WITH TIME ZONE"
        val nanos = if (mysql) "" else ", nanos_time TIMESTAMP(9) WITH TIME ZONE"
        val engine = if (mysql) " ENGINE=InnoDB" else ""
        writer.connection.use { connection ->
            connection.createStatement().use { statement ->
                if (mysql) statement.execute("SET SESSION time_zone = '+00:00'")
                statement.execute("CREATE TABLE dst_observations (utc_local $localType, absolute_time $absoluteType$nanos)$engine")
            }
            val observations = observations(springStart, springEnd) +
                observations(fallStart, fallEnd).filterNot { it == secondRepeatedHour }
            connection.prepareStatement("INSERT INTO dst_observations (utc_local, absolute_time) VALUES (?, ?)").use { insert ->
                val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
                for (instant in observations) {
                    insert.setObject(1, LocalDateTime.ofInstant(instant, ZoneOffset.UTC))
                    if (mysql) insert.setTimestamp(2, Timestamp.from(instant), utc)
                    else insert.setObject(2, instant.atZone(zone).toOffsetDateTime())
                    insert.addBatch()
                }
                insert.executeBatch()
            }
        }
    }

    private fun observations(start: Instant, end: Instant): List<Instant> =
        listOf(start.minus(1, MICROS)) +
            generateSequence(start) { it.plus(1, HOURS) }.takeWhile { it < end.minus(1, HOURS) }.toList() +
            listOf(end.minus(1, MICROS), end)

    private fun verifyWindow(
        adapter: DataPlatformAdapter, suite: SuiteSpec, from: Instant, until: Instant,
        rows: Int, hours: Long, missing: Long, day: Boolean = false,
    ) {
        val column = checkNotNull(suite.scope).timestampColumn
        val units = if (day) listOf("hour", "day") else listOf("hour")
        val buckets = units.map { RuleSpec(it, "required_time_buckets", mapOf("timestampColumn" to column, "bucket" to it)) }
        val report = Conformance.validate(adapter, suite.copy(rules = listOf(exactCount(rows)) + buckets), scope(from, until))
        val results = report.results.associateBy { it.id }
        check(results.getValue("rows").let { it.status == ValidationStatus.PASS && it.targetCount == rows.toLong() }) { report }
        for (unit in units) {
            val expectedCount = if (unit == "hour") hours else 1L
            val expectedMissing = if (unit == "hour") missing else 0L
            val expectedStatus = if (expectedMissing == 0L) ValidationStatus.PASS else ValidationStatus.FAIL
            val result = results.getValue(unit)
            check(result.status == expectedStatus && result.violations == expectedMissing &&
                result.targetCount == expectedCount && result.evaluatedCount == expectedCount) { report }
        }
    }

    private fun scope(from: Instant, until: Instant) = mapOf("from" to from, "until" to until)

    private fun exactCount(rows: Int) = RuleSpec("rows", "row_count_between", mapOf("min" to rows, "max" to rows))
}
