package io.github.kdataexpectations.sql

import io.github.kdataexpectations.core.*
import java.math.BigDecimal
import java.time.Duration

object BuiltInRules {
    fun providers(): List<RuleProvider> = RuleType.entries.map(::SqlRuleProvider)
}

internal enum class RuleType(val id: String, val options: Set<String>, val ratioAllowed: Boolean = false) {
    COLUMN_EXISTS("column_exists", setOf("column")),
    REQUIRED_COLUMNS("required_columns", setOf("columns")),
    ROW_COUNT("row_count_between", setOf("min", "max")),
    GROUPED_COUNT("grouped_row_count_between", setOf("min", "max", "groupBy")),
    NOT_NULL("not_null", setOf("column"), true),
    NULL_RATIO("null_ratio_between", setOf("column", "min", "max")),
    VALUES_BETWEEN("values_between", setOf("column", "min", "max", "lowerInclusive", "upperInclusive"), true),
    VALUES_IN_SET("values_in_set", setOf("column", "values"), true),
    COLUMN_PAIR("column_pair_comparison", setOf("left", "right", "op"), true),
    UNIQUE("unique", setOf("column"), true),
    COMPOUND_UNIQUE("compound_unique", setOf("columns"), true),
    AGGREGATE("aggregate_between", setOf("aggregate", "column", "min", "max", "groupBy")),
    FRESHNESS("freshness", setOf("column", "maxAge", "futureTolerance")),
    BUCKETS("required_time_buckets", setOf("timestampColumn", "bucket")),
    ROLLING("rolling_mean_deviation", setOf(
        "column", "partitionBy", "orderBy", "previousRows", "minBaselineSamples", "thresholdPercent",
        "direction", "zeroBaselinePolicy", "absoluteTolerance"
    ), true),
    PREVIOUS_PERIOD("previous_period_change", setOf(
        "aggregate", "column", "groupBy", "thresholdPercent", "direction", "zeroBaselinePolicy",
        "absoluteTolerance", "missingBaselinePolicy"
    ), true),
    UNEXPECTED_ROWS("unexpected_rows", setOf("platform", "effectiveTarget", "scopeApplication", "sql", "bind"));

    companion object {
        fun forId(id: String): RuleType = entries.firstOrNull { it.id == id }
            ?: throw ValidationException("UNKNOWN_RULE", "Unknown SQL rule type: $id")
    }
}

internal class RuleOptions(val rule: RuleSpec) {
    val options = rule.options
    val nativeSemantics: Boolean get() = optionalString("semantics") == "native"

    fun supportsMetricBatch(type: RuleType): Boolean = rule.sampleLimit == 0 && !nativeSemantics && when (type) {
        RuleType.ROW_COUNT, RuleType.NOT_NULL, RuleType.NULL_RATIO -> true
        RuleType.AGGREGATE -> identifiers("groupBy", required = false).isEmpty()
        else -> false
    }

    fun validate(type: RuleType) {
        val unknown = options.keys - type.options - "semantics"
        if (unknown.isNotEmpty()) invalid("Unknown rule options: ${unknown.sorted().joinToString()}")
        optionalString("semantics")?.let { if (it !in setOf("portable", "native")) invalid("Invalid semantics") }
        if (!type.ratioAllowed && rule.maxFailureRatio != null) invalid("Failure ratio is not defined for this rule")
        if (rule.sampleLimit != 0 && type !in setOf(
                RuleType.NOT_NULL, RuleType.VALUES_BETWEEN, RuleType.VALUES_IN_SET,
                RuleType.COLUMN_PAIR, RuleType.UNEXPECTED_ROWS
            )) invalid("Bounded samples are unsupported for this rule")
        if (rule.sampleLimit !in 0..20 || (rule.sampleLimit > 0 && rule.sampleColumns.isEmpty()) ||
            (rule.sampleLimit == 0 && rule.sampleColumns.isNotEmpty()) ||
            rule.sampleColumns.distinct().size != rule.sampleColumns.size ||
            rule.sampleColumns.size > 32 || rule.sampleColumns.any { it.isBlank() || it.length > 256 || it.any(Char::isISOControl) }
        ) invalid("Samples require a positive limit of at most 20 and explicit unique columns")

        when (type) {
            RuleType.COLUMN_EXISTS, RuleType.NOT_NULL, RuleType.UNIQUE -> identifier("column")
            RuleType.REQUIRED_COLUMNS, RuleType.COMPOUND_UNIQUE -> identifiers("columns")
            RuleType.ROW_COUNT -> bounds(nonnegativeInteger = true)
            RuleType.GROUPED_COUNT -> { bounds(nonnegativeInteger = true); identifiers("groupBy") }
            RuleType.NULL_RATIO -> { identifier("column"); bounds(ratio = true) }
            RuleType.VALUES_BETWEEN -> {
                identifier("column")
                bounds()
                flag("lowerInclusive", true)
                flag("upperInclusive", true)
            }
            RuleType.VALUES_IN_SET -> {
                identifier("column")
                val values = values("values")
                if (values.size > 1000) invalid("At most 1000 set values are supported")
                val families = values.map(::typeFamily).toSet()
                if (families.size != 1) invalid("Set values must have compatible types")
            }
            RuleType.COLUMN_PAIR -> {
                identifier("left"); identifier("right")
                choice("op", setOf("eq", "ne", "gt", "ge", "lt", "le"))
            }
            RuleType.AGGREGATE -> {
                val function = aggregate()
                bounds(nonnegativeInteger = function == "count")
                if (function in setOf("sum", "avg")) {
                    listOfNotNull(options["min"], options["max"]).forEach { decimalValue(it, "bound") }
                }
                identifiers("groupBy", required = false)
            }
            RuleType.FRESHNESS -> {
                identifier("column")
                duration("maxAge", positive = true)
                duration("futureTolerance", default = Duration.ZERO)
            }
            RuleType.BUCKETS -> { identifier("timestampColumn"); choice("bucket", setOf("hour", "day")) }
            RuleType.ROLLING -> {
                identifier("column"); identifiers("partitionBy", required = false); identifiers("orderBy")
                val previous = integer("previousRows", min = 1, max = 100_000)
                integer("minBaselineSamples", min = 1, max = previous, default = previous)
                anomaly()
            }
            RuleType.PREVIOUS_PERIOD -> {
                aggregate()
                identifiers("groupBy", required = false)
                anomaly()
                choice("missingBaselinePolicy", setOf("skip", "fail"), default = "skip")
            }
            RuleType.UNEXPECTED_ROWS -> {
                string("platform")
                string("effectiveTarget")
                choice("scopeApplication", setOf("custom"), default = "custom")
                val sql = string("sql")
                if (NativeSqlPolicy.parameterCount(sql) != bindNames().size) invalid("Native SQL placeholder count does not match bind")
            }
        }
    }

    fun invalid(message: String): Nothing = throw ValidationException("INVALID_RULE", message)

    fun string(key: String): String = optionalString(key) ?: invalid("Missing option: $key")

    fun optionalString(key: String): String? {
        if (key !in options) return null
        return (options[key] as? String)?.takeIf(String::isNotBlank)
            ?: invalid("$key must be a non-empty string")
    }

    fun identifier(key: String): String {
        return string(key).also { if (it.length > 256 || it.any(Char::isISOControl)) invalid("Invalid identifier: $key") }
    }

    fun identifiers(key: String, required: Boolean = true): List<String> {
        if (key !in options && !required) return emptyList()
        val names = (options[key] as? List<*>)?.map { value ->
            (value as? String)?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }
                ?: invalid("$key must contain valid identifiers")
        } ?: invalid("$key must be a list")
        if (names.isEmpty() || names.size > 64 || names.distinct().size != names.size) invalid("$key must contain 1-64 unique identifiers")
        return names
    }

    fun bindNames(): List<String> {
        if ("bind" !in options) return emptyList()
        val names = (options["bind"] as? List<*>)?.map {
            (it as? String)?.takeIf(String::isNotBlank) ?: invalid("bind must contain parameter names")
        } ?: invalid("bind must be a list")
        if (names.size > 1000) invalid("bind exceeds supported parameter count")
        return names
    }

    fun values(key: String): List<Any> {
        val values = options[key] as? List<*> ?: invalid("$key must be a list")
        if (values.isEmpty()) invalid("$key must not be empty")
        return values.map { value -> value?.also { typeFamily(it) } ?: invalid("$key must not contain null") }
    }

    fun decimal(key: String): BigDecimal = decimalValue(options[key] ?: invalid("Missing option: $key"), key)
        .also { requireDecimalPrecision(it, key) }

    fun integer(key: String, min: Int, max: Int, default: Int? = null): Int {
        if (key !in options && default != null) return default
        val parsed = try { decimal(key).intValueExact() }
        catch (_: ArithmeticException) { invalid("$key must be an integer") }
        if (parsed !in min..max) invalid("$key must be in $min..$max")
        return parsed
    }

    fun flag(key: String, default: Boolean): Boolean =
        if (key !in options) default else options[key] as? Boolean ?: invalid("$key must be a boolean")

    fun choice(key: String, choices: Set<String>, default: String? = null): String {
        val value = optionalString(key) ?: default ?: invalid("Missing option: $key")
        if (value !in choices) invalid("$key must be one of ${choices.sorted()}")
        return value
    }

    fun duration(key: String, default: Duration? = null, positive: Boolean = false): Duration {
        if (key !in options && default != null) return default
        val result = try { Duration.parse(string(key)) }
        catch (_: Exception) { invalid("$key must be an ISO-8601 duration") }
        if (result.isNegative || (positive && result.isZero)) invalid("$key has an invalid duration")
        if (result.nano % 1_000 != 0) invalid("$key must have microsecond precision")
        return result
    }

    fun aggregate(): String {
        val aggregate = choice("aggregate", setOf("count", "min", "max", "sum", "avg"))
        if (aggregate != "count" || "column" in options) identifier("column")
        return aggregate
    }

    fun bounds(nonnegativeInteger: Boolean = false, ratio: Boolean = false) {
        if ("min" !in options && "max" !in options) invalid("At least one bound is required")
        val min = options["min"]
        val max = options["max"]
        if (("min" in options && min == null) || ("max" in options && max == null)) invalid("Bounds must not be null")
        for (bound in listOfNotNull(min, max)) {
            typeFamily(bound)
            if (nonnegativeInteger || ratio) {
                val n = decimalValue(bound, "bound")
                if (n.signum() < 0) invalid("Bound must be non-negative")
                if (nonnegativeInteger) {
                    try { n.longValueExact() } catch (_: ArithmeticException) { invalid("Count bound must be an integer") }
                } else if (n > BigDecimal.ONE) invalid("Ratio bound must be in [0,1]")
            }
        }
        if (min != null && max != null) {
            if (typeFamily(min) != typeFamily(max)) invalid("Bounds must have compatible types")
            if (compare(min, max) > 0) invalid("min must not exceed max")
        }
    }

    private fun anomaly() {
        if (decimal("thresholdPercent").signum() <= 0) invalid("thresholdPercent must be positive")
        choice("direction", setOf("both", "above", "below"), "both")
        val zero = choice("zeroBaselinePolicy", setOf("skip", "fail", "absolute"), "skip")
        if (zero == "absolute") {
            if (decimal("absoluteTolerance").signum() <= 0) invalid("absoluteTolerance must be positive")
        } else if ("absoluteTolerance" in options) invalid("absoluteTolerance requires absolute zeroBaselinePolicy")
    }

    private fun typeFamily(value: Any): String = when (value) {
            is Number -> { requireDecimalPrecision(decimalValue(value, "value"), "value"); "number" }
        is String -> "string"
        is Boolean -> "boolean"
        is java.time.Instant -> {
            if (value.nano % 1_000 != 0) invalid("Instant bound must have microsecond precision")
            "instant"
        }
        is java.time.LocalDate -> "date"
        is java.time.LocalDateTime -> {
            if (value.nano % 1_000 != 0) invalid("Local date-time bound must have microsecond precision")
            "datetime"
        }
        else -> invalid("Unsupported bound value type")
    }

    private fun requireDecimalPrecision(value: BigDecimal, name: String) {
        if (nativeSemantics || value.signum() == 0) return
        val normalized = value.stripTrailingZeros()
        val scale = normalized.scale().toLong()
        val digits = normalized.precision().toLong() - scale
        if (scale > 9 || digits > 29) invalid("$name exceeds portable DECIMAL(38,9) precision")
    }

    private fun compare(left: Any, right: Any): Int = when {
        left is Number && right is Number -> decimalValue(left, "min").compareTo(decimalValue(right, "max"))
        left is String && right is String -> compareUtf8(left, right)
        left is Boolean && right is Boolean -> left.compareTo(right)
        left is java.time.Instant && right is java.time.Instant -> left.compareTo(right)
        left is java.time.LocalDate && right is java.time.LocalDate -> left.compareTo(right)
        left is java.time.LocalDateTime && right is java.time.LocalDateTime -> left.compareTo(right)
        else -> invalid("Bound comparison type is unsupported")
    }

    private fun compareUtf8(left: String, right: String): Int {
        val a = left.toByteArray(Charsets.UTF_8)
        val b = right.toByteArray(Charsets.UTF_8)
        for (index in 0 until minOf(a.size, b.size)) {
            val result = (a[index].toInt() and 0xff).compareTo(b[index].toInt() and 0xff)
            if (result != 0) return result
        }
        return a.size.compareTo(b.size)
    }
}

internal fun decimalValue(value: Any, name: String): BigDecimal {
    return try {
        when (value) {
            is BigDecimal -> value
            is Number -> value.toString().toBigDecimal()
            else -> throw NumberFormatException()
        }
    } catch (_: NumberFormatException) {
        throw ValidationException("INVALID_RULE", "$name must be a finite number")
    }
}

private class SqlRuleProvider(private val ruleType: RuleType) : SnapshotBatchRuleProvider {
    override val type: String get() = ruleType.id

    override fun batchOperation(rule: RuleSpec, request: ExecutionRequest): PlanOperation? =
        if (RuleOptions(rule).supportsMetricBatch(ruleType)) plan(rule, request) else null

    override fun validate(rule: RuleSpec) = RuleOptions(rule).validate(ruleType)

    override fun validateForSuite(rule: RuleSpec, suite: SuiteSpec) {
        val options = RuleOptions(rule)
        options.validate(ruleType)
        when (ruleType) {
            RuleType.BUCKETS -> {
                val scope = suite.scope ?: options.invalid("Time buckets require an explicit suite scope")
                if (options.identifier("timestampColumn") != scope.timestampColumn) {
                    options.invalid("Time bucket column must match suite scope")
                }
            }
            RuleType.PREVIOUS_PERIOD -> {
                if (suite.scope == null) options.invalid("Previous period requires an explicit suite scope")
            }
            RuleType.ROLLING -> suite.scope?.let {
                if (options.identifiers("orderBy").first() != it.timestampColumn) {
                    options.invalid("A scoped rolling rule must order first by its time column")
                }
            }
            RuleType.UNEXPECTED_ROWS -> {
                if (options.bindNames().any { it !in suite.parameters }) options.invalid("Native bind refers to an undeclared parameter")
            }
            else -> Unit
        }
    }

    override fun evaluate(rule: RuleSpec, result: QueryResult): RuleOutcome {
        if (ruleType == RuleType.COLUMN_EXISTS || ruleType == RuleType.REQUIRED_COLUMNS) {
            val options = RuleOptions(rule)
            val expected = if (ruleType == RuleType.COLUMN_EXISTS) listOf(options.identifier("column")) else options.identifiers("columns")
            val missing = expected - result.columns.toSet()
            return RuleOutcome(
                violations = missing.size.toLong(),
                targetCount = expected.size.toLong(),
                evaluatedCount = expected.size.toLong(),
                observed = mapOf("columns" to result.columns, "missingColumns" to missing)
            )
        }

        val sampling = rule.sampleLimit > 0
        if (sampling && result.rows.isEmpty()) {
            return if (ruleType == RuleType.UNEXPECTED_ROWS) RuleOutcome()
            else RuleOutcome(targetCount = 0, eligibleCount = 0, evaluatedCount = 0, reason = "NO_DATA", noData = true)
        }
        if ((!sampling && result.rows.size != 1) || (sampling && result.rows.size > rule.sampleLimit)) {
            throw ValidationException("INVALID_RESULT", "Rule query returned an invalid metrics shape")
        }
        val rows = result.rows.map { row -> row.mapKeys { it.key.lowercase(java.util.Locale.ROOT) } }
        val row = rows.first()
        fun count(key: String): Long? = row[key]?.let { value ->
            try {
                if (value !is Number) throw ArithmeticException()
                value.toString().toBigDecimal().longValueExact().also { if (it < 0) throw ArithmeticException() }
            } catch (_: ArithmeticException) {
                throw ValidationException("INVALID_RESULT", "Expected non-negative integral metric: $key")
            } catch (_: NumberFormatException) {
                throw ValidationException("INVALID_RESULT", "Expected integral metric: $key")
            }
        }
        if ((count("dq_invalid") ?: 0) > 0) {
            throw ValidationException("INVALID_ORDER_KEY", "Non-unique or NULL ordering key")
        }
        val violations = count("dq_violations") ?: throw ValidationException("INVALID_RESULT", "Missing violation count")
        val target = count("dq_target")
        val eligible = count("dq_eligible")
        val evaluated = count("dq_evaluated") ?: eligible
        val skipped = count("dq_skipped") ?: 0L
        val missingHistory = count("dq_history_missing") ?: 0L
        val zeroBaseline = count("dq_zero_baseline") ?: 0L
        val noData = (count("dq_no_data") ?: 0) > 0
        val reason = when {
            missingHistory > 0 && zeroBaseline > 0 -> "PARTIAL_EVALUATION"
            missingHistory > 0 -> "INSUFFICIENT_HISTORY"
            zeroBaseline > 0 -> "UNDEFINED_BASELINE"
            noData -> "NO_DATA"
            skipped > 0 -> "PARTIAL_EVALUATION"
            else -> null
        }

        val metricKeys = mapOf(
            "dq_observed" to "value",
            "dq_null_count" to "nullCount",
            "dq_duplicate_rows" to "duplicateRows",
            "dq_duplicate_groups" to "duplicateGroups",
            "dq_excess_rows" to "excessRows",
            "dq_max_deviation_percent" to "maxDeviationPercent",
            "dq_history_missing" to "insufficientHistoryCount",
            "dq_zero_baseline" to "undefinedBaselineCount",
            "dq_latest" to "latest",
            "dq_future_count" to "futureCount",
            "dq_missing_current" to "missingCurrentCount"
        )
        val observations = metricKeys.filterKeys { it in row }.map { (key, name) -> name to row[key] }.toMap()
        val samples = if (sampling) {
            if (rows.any { it["dq_violations"] != row["dq_violations"] || it["dq_target"] != row["dq_target"] ||
                    it["dq_eligible"] != row["dq_eligible"] }) {
                throw ValidationException("INVALID_RESULT", "Sample rows disagree about exact totals")
            }
            if (rows.any { (it["dq_has_sample"] as? Number)?.toInt() !in setOf(0, 1) }) {
                throw ValidationException("INVALID_RESULT", "Missing or invalid sample marker")
            }
            rows.filter { (it["dq_has_sample"] as Number).toInt() == 1 }.map { sample ->
                rule.sampleColumns.mapIndexed { index, column ->
                    val key = "dq_sample_$index"
                    if (key !in sample) throw ValidationException("INVALID_RESULT", "Missing projected sample column")
                    column to sample[key]
                }.toMap()
            }.also {
                if (it.size.toLong() != minOf(rule.sampleLimit.toLong(), violations)) {
                    throw ValidationException("INVALID_RESULT", "Sample count disagrees with exact violations")
                }
            }
        } else emptyList()

        return RuleOutcome(
            violations = violations, targetCount = target, eligibleCount = eligible,
            evaluatedCount = evaluated, skippedCount = skipped,
            observed = observations, reason = reason, noData = noData, samples = samples
        )
    }
}
