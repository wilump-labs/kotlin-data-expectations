package io.github.kdataexpectations.sql

import io.github.kdataexpectations.core.*
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Compiles the common logical rule operation to a bounded SQL metrics query.
 * No rule needs to fetch original observations into the JVM. Values are bound in
 * the order they occur in the statement, and identifiers are quoted by the dialect.
 */
class SqlCompiler(private val dialect: SqlDialect) {
    fun compile(op: PlanOperation, columnTypes: Map<String, SqlColumnKind> = emptyMap()): CompiledPlan =
        Compilation(dialect, op, columnTypes).compile()

    /** Supplies the column labels whose SQL types use integral arithmetic. */
    fun compile(op: PlanOperation, columnTypes: Map<String, SqlColumnKind>, integralColumns: Set<String>): CompiledPlan =
        Compilation(dialect, op, columnTypes, integralColumns).compile()

    fun compileBatch(operations: List<PlanOperation>, columnTypes: Map<String, SqlColumnKind>): CompiledBatch? {
        if (operations.size !in 2..SnapshotBatchRunContext.MAX_OPERATIONS) return null
        val first = operations.first()
        val suite = first.request.suite
        if (suite.consistency != ConsistencyMode.SNAPSHOT || suite.dataset !is DatasetRef.Relation ||
            operations.any { it.native != null || it.request != first.request }) return null
        return try {
            Compilation(dialect, first, columnTypes).compileBatch(operations)
        } catch (_: ValidationException) {
            null // Standalone compilation reports invalid options and column types against the offending rule.
        }
    }
}

private class Compilation(
    private val dialect: SqlDialect,
    op: PlanOperation,
    private val columnTypes: Map<String, SqlColumnKind>,
    private val integralColumns: Set<String> = emptySet(),
) {
    private val rule = op.rule
    private val request = op.request
    private val nativePlan = op.native
    private val options = RuleOptions(rule)
    private val bindings = mutableListOf<BoundValue>()
    private val nativeDataset = request.suite.dataset is DatasetRef.Query
    private val nullFails get() = rule.nullPolicy == NullPolicy.FAIL
    private val ctePrefix = run {
        // Avoid shadowing an unqualified source table or a CTE in trusted native SQL.
        val sourceText = when (val target = request.suite.dataset) {
            is DatasetRef.Relation -> listOfNotNull(target.relation.catalog, target.relation.schema, target.relation.name).joinToString(".")
            is DatasetRef.Query -> target.sql
        }
        generateSequence(0) { it + 1 }
            .map { if (it == 0) "dq_" else "dq${it}_" }
            .first { !sourceText.contains(it, ignoreCase = true) }
    }

    private fun cte(name: String): String = ctePrefix + name

    fun compile(): CompiledPlan {
        nativePlan?.let { plan ->
            if (request.suite.consistency != ConsistencyMode.STATEMENT) {
                throw ValidationException("UNSUPPORTED_CONSISTENCY", "Native query plans require statement consistency")
            }
            if (plan.effectiveTarget.isBlank()) throw ValidationException("INVALID_RULE", "Native plan must identify its effective target")
            val direct = plan.boundValues
            if (direct != null) {
                if (plan.bind.isNotEmpty() || direct.size > 1000 || dialect.id != plan.platform ||
                    NativeSqlPolicy.parameterCount(plan.sql) != direct.size
                ) throw ValidationException("INVALID_SQL_BIND", "Native plan has invalid platform or bound values")
                bindings.addAll(direct)
            } else bindNative(plan.sql, plan.platform, plan.bind)
            val suffix = if (plan.shape == ResultShape.METADATA) " WHERE 1 = 0" else " LIMIT 10001"
            return CompiledPlan("SELECT * FROM (${plan.sql}) AS dq_native$suffix", bindings.toList(), plan.shape, nativeSql = true)
        }
        val type = RuleType.forId(rule.type)
        options.validate(type)
        validateColumns(type)
        val sql = when (type) {
            RuleType.COLUMN_EXISTS, RuleType.REQUIRED_COLUMNS -> metadata()
            RuleType.ROW_COUNT -> counts(grouped = false)
            RuleType.GROUPED_COUNT -> counts(grouped = true)
            RuleType.NOT_NULL -> notNull()
            RuleType.NULL_RATIO -> nullRatio()
            RuleType.VALUES_BETWEEN -> valuesBetween()
            RuleType.VALUES_IN_SET -> valuesInSet()
            RuleType.COLUMN_PAIR -> columnPair()
            RuleType.UNIQUE -> uniqueness(listOf(options.identifier("column")))
            RuleType.COMPOUND_UNIQUE -> uniqueness(options.identifiers("columns"))
            RuleType.AGGREGATE -> aggregate()
            RuleType.FRESHNESS -> freshness()
            RuleType.BUCKETS -> timeBuckets()
            RuleType.ROLLING -> rolling()
            RuleType.PREVIOUS_PERIOD -> previousPeriod()
            RuleType.UNEXPECTED_ROWS -> unexpectedRows()
        }
        val shape = if (type == RuleType.COLUMN_EXISTS || type == RuleType.REQUIRED_COLUMNS) ResultShape.METADATA else ResultShape.ROWS
        return CompiledPlan(sql, bindings.toList(), shape, nativeSql = nativeDataset || type == RuleType.UNEXPECTED_ROWS)
    }

    fun compileBatch(operations: List<PlanOperation>): CompiledBatch? {
        val scopeSql = scoped()
        val aggregates = linkedMapOf<String, String>()
        val projections = mutableListOf<String>()
        val ruleColumns = operations.mapIndexed { index, operation ->
            val compiler = Compilation(dialect, operation, columnTypes)
            val fields = compiler.batchFields { expression ->
                aggregates.getOrPut(expression) { "dq_metric_${aggregates.size}" }
            } ?: return null
            bindings.addAll(compiler.bindings)
            fields.entries.associate { (metric, expression) ->
                val label = "dq_batch_${index}_$metric"
                projections.add("$expression AS ${q(label)}")
                label to metric
            }
        }
        val metrics = aggregates.entries.joinToString(", ") { (expression, alias) -> "$expression AS $alias" }
        val sql = """
            $scopeSql, ${cte("metrics")} AS (SELECT $metrics FROM ${cte("data")})
            SELECT ${projections.joinToString(", ")}
            FROM ${cte("metrics")}
        """.trimIndent()
        return CompiledBatch(CompiledPlan(sql, bindings.toList()), ruleColumns)
    }

    private fun batchFields(metric: (String) -> String): Map<String, String>? {
        val type = RuleType.forId(rule.type)
        if (!options.supportsMetricBatch(type)) return null
        options.validate(type)
        validateColumns(type)
        return when (type) {
            RuleType.ROW_COUNT -> {
                val count = metric("COUNT(*)")
                mapOf("dq_target" to count, "dq_observed" to count,
                    "dq_violations" to "CASE WHEN ${bounded(count)} THEN 0 ELSE 1 END")
            }
            RuleType.NOT_NULL -> {
                val count = metric("COUNT(*)")
                val nulls = metric(sum("${q(options.identifier("column"))} IS NULL"))
                mapOf("dq_target" to count, "dq_eligible" to count, "dq_violations" to nulls,
                    "dq_null_count" to nulls, "dq_no_data" to "CASE WHEN $count = 0 THEN 1 ELSE 0 END")
            }
            RuleType.NULL_RATIO -> {
                val count = metric("COUNT(*)")
                val nulls = metric(sum("${q(options.identifier("column"))} IS NULL"))
                mapOf("dq_target" to count, "dq_null_count" to nulls,
                    "dq_observed" to nullRatioValue(nulls, count),
                    "dq_violations" to "CASE WHEN $count = 0 OR (${nullRatioTest(nulls, count)}) THEN 0 ELSE 1 END",
                    "dq_no_data" to "CASE WHEN $count = 0 THEN 1 ELSE 0 END")
            }
            RuleType.AGGREGATE -> {
                val function = options.aggregate().uppercase(java.util.Locale.ROOT)
                val columnName = options.optionalString("column")
                if (function != "COUNT" && columnName?.let(::kind) != SqlColumnKind.EXACT_NUMBER) return null
                val column = columnName?.let(::q) ?: "*"
                val value = metric("$function($column)")
                val test = if (function == "AVG") averageTest(metric("SUM($column)"), metric("COUNT($column)"))
                else bounded(value)
                val hasValue = "CASE WHEN $value IS NULL THEN 0 ELSE 1 END"
                val noValue = "CASE WHEN $value IS NULL THEN 1 ELSE 0 END"
                mapOf("dq_target" to "1", "dq_evaluated" to hasValue, "dq_skipped" to noValue,
                    "dq_violations" to "CASE WHEN $value IS NULL OR ($test) THEN 0 ELSE 1 END",
                    "dq_no_data" to noValue, "dq_observed" to value)
            }
            else -> null
        }
    }

    private fun q(name: String) = dialect.quoteIdentifier(name)

    private fun kind(column: String): SqlColumnKind? {
        if (columnTypes.isEmpty()) return null
        return columnTypes[column] ?: throw ValidationException("UNKNOWN_COLUMN", "Unknown column: $column")
    }

    private fun scalar(column: String): SqlColumnKind? =
        kind(column).also { if (it == SqlColumnKind.OTHER) unsupported("Unsupported scalar column type: $column") }

    private fun number(column: String) {
        val kind = scalar(column)
        if (kind != null && kind !in setOf(SqlColumnKind.EXACT_NUMBER, SqlColumnKind.APPROX_NUMBER)) {
            unsupported("A numeric column is required: $column")
        }
    }

    private fun timestamp(column: String) {
        val kind = scalar(column)
        if (kind != null && kind !in setOf(SqlColumnKind.TIMESTAMP, SqlColumnKind.LOCAL_DATE_TIME)) {
            unsupported("A timestamp or UTC local date-time column is required: $column")
        }
    }

    private fun unsupported(message: String): Nothing = throw ValidationException("UNSUPPORTED_CAPABILITY", message)

    private fun compatible(column: String, value: Any) {
        val kind = scalar(column) ?: return
        if (kind == SqlColumnKind.EXACT_NUMBER && !options.nativeSemantics && (value is Float || value is Double)) {
            unsupported("Portable exact numeric columns require an exact integer or decimal bound: $column")
        }
        val correct = when (kind) {
            SqlColumnKind.TEXT -> value is String
            SqlColumnKind.EXACT_NUMBER, SqlColumnKind.APPROX_NUMBER -> value is Number
            SqlColumnKind.DATE -> value is java.time.LocalDate
            SqlColumnKind.TIMESTAMP -> value is Instant
            SqlColumnKind.LOCAL_DATE_TIME -> value is java.time.LocalDateTime
            SqlColumnKind.BOOLEAN -> value is Boolean
            SqlColumnKind.OTHER -> false
        }
        if (!correct) unsupported("Incompatible column and bound value types: $column")
    }

    private fun validateColumns(type: RuleType) {
        if (columnTypes.isEmpty() || type in setOf(RuleType.COLUMN_EXISTS, RuleType.REQUIRED_COLUMNS, RuleType.UNEXPECTED_ROWS)) return
        request.scope?.let { timestamp(it.timestampColumn) }
        rule.sampleColumns.forEach(::scalar)
        when (type) {
            RuleType.ROW_COUNT -> Unit
            RuleType.GROUPED_COUNT -> options.identifiers("groupBy").forEach(::scalar)
            RuleType.NOT_NULL, RuleType.NULL_RATIO -> kind(options.identifier("column"))
            RuleType.VALUES_BETWEEN -> {
                val column = options.identifier("column")
                listOfNotNull(options.options["min"], options.options["max"]).forEach { compatible(column, it) }
            }
            RuleType.VALUES_IN_SET -> options.values("values").forEach { compatible(options.identifier("column"), it) }
            RuleType.COLUMN_PAIR -> {
                val left = scalar(options.identifier("left"))
                val right = scalar(options.identifier("right"))
                val numeric = setOf(SqlColumnKind.EXACT_NUMBER, SqlColumnKind.APPROX_NUMBER)
                if (left != right && !(options.nativeSemantics && left in numeric && right in numeric)) {
                    unsupported("Compared columns must have compatible scalar types")
                }
                if (left == SqlColumnKind.BOOLEAN && options.string("op") !in setOf("eq", "ne")) {
                    unsupported("Boolean column comparison only supports eq and ne")
                }
            }
            RuleType.UNIQUE -> scalar(options.identifier("column"))
            RuleType.COMPOUND_UNIQUE -> options.identifiers("columns").forEach(::scalar)
            RuleType.AGGREGATE, RuleType.PREVIOUS_PERIOD -> {
                options.identifiers("groupBy", required = false).forEach(::scalar)
                val fn = options.aggregate()
                options.optionalString("column")?.let { column ->
                    if (fn == "count") kind(column)
                    else if (type == RuleType.PREVIOUS_PERIOD || fn in setOf("sum", "avg")) number(column)
                    else scalar(column)
                    if (type == RuleType.AGGREGATE && fn != "count") {
                        listOfNotNull(options.options["min"], options.options["max"]).forEach { compatible(column, it) }
                    }
                }
                if (type == RuleType.AGGREGATE && fn == "count" &&
                    listOfNotNull(options.options["min"], options.options["max"]).any { it !is Number }
                ) unsupported("COUNT bounds must be numeric")
            }
            RuleType.FRESHNESS -> timestamp(options.identifier("column"))
            RuleType.BUCKETS -> timestamp(options.identifier("timestampColumn"))
            RuleType.ROLLING -> {
                number(options.identifier("column"))
                options.identifiers("partitionBy", required = false).forEach(::scalar)
                options.identifiers("orderBy").forEach(::scalar)
            }
            RuleType.COLUMN_EXISTS, RuleType.REQUIRED_COLUMNS, RuleType.UNEXPECTED_ROWS -> Unit
        }
    }

    private fun p(value: Any?): String {
        // JDBC double parameters may coerce an exact DECIMAL column to a floating
        // comparison. Portable rule bounds retain the canonical decimal value.
        val bound = if (!options.nativeSemantics && (value is Float || value is Double)) decimalValue(value, "bound") else value
        bindings.add(BoundValue(bound))
        return "?"
    }

    private fun decimalFactor(value: Any): String {
        val parameter = p(value)
        // An integral operand can make H2 round an untyped factor before multiplication.
        // Portable rule validation already restricts factors to this exact decimal type.
        return if (options.nativeSemantics) parameter else "CAST($parameter AS DECIMAL(38,9))"
    }

    private fun time(value: Instant, column: String): String {
        if (value.nano % 1_000 != 0) unsupported("Timestamp boundaries require microsecond precision")
        bindings.add(BoundValue(value))
        return if (dialect is SqlTypedTimestampDialect) dialect.timestampParameter(kind(column)) else dialect.timestampParameter()
    }

    private fun bindNative(sql: String, platform: String, names: List<String>) {
        if (dialect.id != platform) throw ValidationException("PLATFORM_MISMATCH", "Native query targets a different platform")
        if (NativeSqlPolicy.parameterCount(sql) != names.size) throw ValidationException("INVALID_SQL_BIND", "Native SQL placeholder count mismatch")
        names.forEach { name ->
            bindings.add(request.parameters[name] ?: throw ValidationException("INVALID_SQL_BIND", "Missing native SQL parameter: $name"))
        }
    }

    private fun source(): String = when (val target = request.suite.dataset) {
        is DatasetRef.Relation -> dialect.relation(target.relation)
        is DatasetRef.Query -> {
            bindNative(target.sql, target.platform, target.bind)
            "(${target.sql}) AS dq_native"
        }
    }

    private fun scopePredicate(scope: ResolvedScope = request.scope ?: throw ValidationException("INVALID_SCOPE", "Rule requires a time scope")): String {
        val column = q(scope.timestampColumn)
        return "$column >= ${time(scope.from, scope.timestampColumn)} AND $column < ${time(scope.toExclusive, scope.timestampColumn)}"
    }

    private fun raw(): String = "WITH ${cte("raw")} AS (SELECT * FROM ${source()})"

    private fun scoped(): String {
        val raw = raw()
        val predicate = request.scope?.let { " WHERE " + scopePredicate(it) }.orEmpty()
        return "$raw, ${cte("data")} AS (SELECT * FROM ${cte("raw")}$predicate)"
    }

    private fun metadata(): String = "SELECT * FROM ${source()} WHERE 1 = 0"

    private fun sum(condition: String): String = "COALESCE(SUM(CASE WHEN $condition THEN 1 ELSE 0 END), 0)"

    private fun sumExpression(expression: String): String = "COALESCE(SUM($expression), 0)"

    private fun comparable(expression: String, sampleValue: Any?): String =
        if (!options.nativeSemantics && sampleValue is String) dialect.exactText(expression) else expression

    private fun groupKey(column: String, expression: String = q(column)): String =
        if (options.nativeSemantics || kind(column)?.let { it != SqlColumnKind.TEXT } == true) expression
        else dialect.exactText(expression)

    private fun groupedBy(columns: List<String>): String =
        if (columns.isEmpty()) "" else " GROUP BY " + columns.joinToString(", ") { groupKey(it) }

    private fun bounded(
        expression: String,
        lowerInclusive: Boolean = true,
        upperInclusive: Boolean = true,
        binary: Boolean = false,
    ): String {
        fun lhs(value: Any) = if (binary) expression else comparable(expression, value)
        val predicates = mutableListOf<String>()
        options.options["min"]?.let { value ->
            predicates += "${lhs(value)} ${if (lowerInclusive) ">=" else ">"} ${comparable(p(value), value)}"
        }
        options.options["max"]?.let { value ->
            predicates += "${lhs(value)} ${if (upperInclusive) "<=" else "<"} ${comparable(p(value), value)}"
        }
        return predicates.joinToString(" AND ", "(", ")")
    }

    private fun counts(grouped: Boolean): String {
        val prefix = scoped()
        val group = if (grouped) groupedBy(options.identifiers("groupBy")) else ""
        val test = bounded("dq_metric")
        val base = "$prefix, ${cte("values")} AS (SELECT COUNT(*) AS dq_metric FROM ${cte("data")}$group)"
        if (!grouped) {
            return "$base SELECT dq_metric AS dq_target, dq_metric AS dq_observed, CASE WHEN $test THEN 0 ELSE 1 END AS dq_violations FROM ${cte("values")}"
        }
        return "$base SELECT COUNT(*) AS dq_target, COUNT(*) AS dq_evaluated, ${sum("NOT ($test)")} AS dq_violations, CASE WHEN COUNT(*) = 0 THEN 1 ELSE 0 END AS dq_no_data FROM ${cte("values")}"
    }

    private fun notNull(): String {
        val prefix = scoped()
        val column = q(options.identifier("column"))
        if (rule.sampleLimit > 0) return sampledPredicate(prefix, "$column IS NULL", "1 = 1", nullCategory = 1, nullCount = true)
        return """
            $prefix
            SELECT COUNT(*) AS dq_target, COUNT(*) AS dq_eligible,
                ${sum("$column IS NULL")} AS dq_violations,
                ${sum("$column IS NULL")} AS dq_null_count,
                CASE WHEN COUNT(*) = 0 THEN 1 ELSE 0 END AS dq_no_data
            FROM ${cte("data")}
        """.trimIndent()
    }

    private fun nullRatio(): String {
        val prefix = scoped()
        val column = q(options.identifier("column"))
        return """
            $prefix,
            ${cte("values")} AS (
                SELECT COUNT(*) AS dq_target, ${sum("$column IS NULL")} AS dq_null_count FROM ${cte("data")}
            )
            SELECT dq_target, dq_null_count,
                ${nullRatioValue("dq_null_count", "dq_target")} AS dq_observed,
                CASE WHEN dq_target = 0 OR (${nullRatioTest("dq_null_count", "dq_target")}) THEN 0 ELSE 1 END AS dq_violations,
                CASE WHEN dq_target = 0 THEN 1 ELSE 0 END AS dq_no_data
            FROM ${cte("values")}
        """.trimIndent()
    }

    private fun nullRatioValue(nulls: String, count: String): String =
        "CAST($nulls AS DECIMAL(38,18)) / NULLIF($count, 0)"

    private fun nullRatioTest(nulls: String, count: String): String = listOfNotNull(
        options.options["min"]?.let { "$nulls >= ${decimalFactor(it)} * $count" },
        options.options["max"]?.let { "$nulls <= ${decimalFactor(it)} * $count" },
    ).joinToString(" AND ")

    private fun valuesBetween(): String {
        val prefix = scoped()
        val column = q(options.identifier("column"))
        val test = bounded(column, options.flag("lowerInclusive", true), options.flag("upperInclusive", true))
        return rowPredicate(prefix, "$column IS NULL", test)
    }

    private fun valuesInSet(): String {
        val prefix = scoped()
        val column = q(options.identifier("column"))
        val values = options.values("values")
        val test = "${comparable(column, values.first())} IN (${values.joinToString(", ") { comparable(p(it), it) }})"
        return rowPredicate(prefix, "$column IS NULL", test)
    }

    private fun columnPair(): String {
        val prefix = scoped()
        val left = q(options.identifier("left"))
        val right = q(options.identifier("right"))
        val operator = when (options.choice("op", setOf("eq", "ne", "gt", "ge", "lt", "le"))) {
            "eq" -> "="
            "ne" -> "<>"
            "gt" -> ">"
            "ge" -> ">="
            "lt" -> "<"
            else -> "<="
        }
        val preciseText = !options.nativeSemantics && kind(options.identifier("left")) == SqlColumnKind.TEXT
        val lhs = if (preciseText) dialect.exactText(left) else left
        val rhs = if (preciseText) dialect.exactText(right) else right
        return rowPredicate(prefix, "$left IS NULL OR $right IS NULL", "$lhs $operator $rhs")
    }

    private fun rowPredicate(prefix: String, nullPredicate: String, test: String): String {
        val nullCategory = if (nullFails) 1 else 2
        if (rule.sampleLimit > 0) return sampledPredicate(prefix, nullPredicate, test, nullCategory)
        return """
            $prefix,
            ${cte("classified")} AS (
                SELECT CASE WHEN ($nullPredicate) THEN $nullCategory WHEN ($test) THEN 0 ELSE 1 END AS dq_status
                FROM ${cte("data")}
            )
            SELECT COUNT(*) AS dq_target,
                ${sum("dq_status <> 2")} AS dq_eligible,
                ${sum("dq_status = 1")} AS dq_violations,
                CASE WHEN ${sum("dq_status <> 2")} = 0 THEN 1 ELSE 0 END AS dq_no_data
            FROM ${cte("classified")}
        """.trimIndent()
    }

    private fun sampledPredicate(
        prefix: String,
        nullPredicate: String,
        test: String,
        nullCategory: Int,
        nullCount: Boolean = false,
    ): String {
        val projections = rule.sampleColumns.mapIndexed { index, column -> "${q(column)} AS dq_sample_$index" }
        val sampleColumns = rule.sampleColumns.indices.map { "dq_sample_$it" }
        val masked = sampleColumns.joinToString(", ") { "CASE WHEN dq_status = 1 THEN $it ELSE NULL END AS $it" }
        val nullMetric = if (nullCount) ", SUM(CASE WHEN dq_status = 1 THEN 1 ELSE 0 END) OVER () AS dq_null_count" else ""
        val nullOutput = if (nullCount) ", dq_null_count" else ""
        return """
            $prefix,
            ${cte("classified")} AS (
                SELECT CASE WHEN ($nullPredicate) THEN $nullCategory WHEN ($test) THEN 0 ELSE 1 END AS dq_status,
                    ${projections.joinToString(", ")}
                FROM ${cte("data")}
            ),
            ${cte("window")} AS (
                SELECT dq_status, ${sampleColumns.joinToString(", ")}, COUNT(*) OVER () AS dq_target,
                    SUM(CASE WHEN dq_status <> 2 THEN 1 ELSE 0 END) OVER () AS dq_eligible,
                    SUM(CASE WHEN dq_status = 1 THEN 1 ELSE 0 END) OVER () AS dq_violations$nullMetric
                FROM ${cte("classified")}
            )
            SELECT dq_target, dq_eligible, dq_violations$nullOutput,
                CASE WHEN dq_eligible = 0 THEN 1 ELSE 0 END AS dq_no_data,
                CASE WHEN dq_status = 1 THEN 1 ELSE 0 END AS dq_has_sample, $masked
            FROM ${cte("window")}
            ORDER BY CASE WHEN dq_status = 1 THEN 0 ELSE 1 END
            LIMIT ${rule.sampleLimit}
        """.trimIndent()
    }

    private fun uniqueness(columns: List<String>): String {
        val prefix = scoped()
        val nullPredicate = columns.joinToString(" OR ") { "${q(it)} IS NULL" }
        val keys = columns.joinToString(", ") { groupKey(it) }
        val nullViolations = if (nullFails) "WHEN dq_missing = 1 THEN dq_size" else "WHEN dq_missing = 1 THEN 0"
        val eligible = if (nullFails) "dq_size" else "CASE WHEN dq_missing = 0 THEN dq_size ELSE 0 END"
        return """
            $prefix,
            ${cte("groups")} AS (
                SELECT CASE WHEN ($nullPredicate) THEN 1 ELSE 0 END AS dq_missing, COUNT(*) AS dq_size
                FROM ${cte("data")} GROUP BY $keys, CASE WHEN ($nullPredicate) THEN 1 ELSE 0 END
            )
            SELECT ${sumExpression("dq_size")} AS dq_target,
                ${sumExpression(eligible)} AS dq_eligible,
                ${sumExpression("CASE $nullViolations WHEN dq_size > 1 THEN dq_size ELSE 0 END")} AS dq_violations,
                ${sumExpression("CASE WHEN dq_missing = 0 AND dq_size > 1 THEN dq_size ELSE 0 END")} AS dq_duplicate_rows,
                ${sum("dq_missing = 0 AND dq_size > 1")} AS dq_duplicate_groups,
                ${sumExpression("CASE WHEN dq_missing = 0 AND dq_size > 1 THEN dq_size - 1 ELSE 0 END")} AS dq_excess_rows,
                CASE WHEN ${sumExpression(eligible)} = 0 THEN 1 ELSE 0 END AS dq_no_data
            FROM ${cte("groups")}
        """.trimIndent()
    }

    private fun aggregate(): String {
        val prefix = scoped()
        val function = options.aggregate().uppercase(java.util.Locale.ROOT)
        val columnName = options.optionalString("column")
        val column = columnName?.let(::q) ?: "*"
        val groups = options.identifiers("groupBy", required = false)
        val group = groupedBy(groups)
        val binary = !options.nativeSemantics && function in setOf("MIN", "MAX") &&
            columnName?.let(::kind) == SqlColumnKind.TEXT
        val expression = if (binary) dialect.exactText(column) else column
        val avgDetails = if (function == "AVG") ", SUM($column) AS dq_total, COUNT($column) AS dq_n" else ""
        val test = if (function == "AVG") averageTest("dq_total", "dq_n")
        else bounded("dq_metric", binary = binary)
        val observed = if (groups.isEmpty()) ", ${if (binary) dialect.decodeExactText("MAX(dq_metric)") else "MAX(dq_metric)"} AS dq_observed" else ""
        return """
            $prefix,
            ${cte("values")} AS (SELECT $function($expression) AS dq_metric$avgDetails FROM ${cte("data")}$group),
            ${cte("flags")} AS (
                SELECT dq_metric, CASE WHEN dq_metric IS NULL THEN 2 WHEN $test THEN 0 ELSE 1 END AS dq_status FROM ${cte("values")}
            )
            SELECT COUNT(*) AS dq_target, ${sum("dq_status <> 2")} AS dq_evaluated,
                ${sum("dq_status = 2")} AS dq_skipped, ${sum("dq_status = 1")} AS dq_violations,
                CASE WHEN ${sum("dq_status <> 2")} = 0 THEN 1 ELSE 0 END AS dq_no_data$observed
            FROM ${cte("flags")}
        """.trimIndent()
    }

    private fun averageTest(total: String, count: String): String = listOfNotNull(
        options.options["min"]?.let { "($total >= ${decimalFactor(it)} * $count)" },
        options.options["max"]?.let { "($total <= ${decimalFactor(it)} * $count)" },
    ).joinToString(" AND ")

    private fun freshness(): String {
        val prefix = scoped()
        val name = options.identifier("column")
        val column = q(name)
        val instant = request.referenceTime.truncatedTo(ChronoUnit.MICROS)
        val reference = time(instant, name)
        val future = time(instant.plus(options.duration("futureTolerance", default = Duration.ZERO)), name)
        val cutoff = time(instant.minus(options.duration("maxAge", positive = true)), name)
        return """
            $prefix,
            ${cte("fresh")} AS (
                SELECT COUNT(*) AS dq_target,
                    MAX(CASE WHEN $column <= $reference THEN $column ELSE NULL END) AS dq_latest,
                    ${sum("$column > $future")} AS dq_future_count
                FROM ${cte("data")}
            )
            SELECT dq_target, dq_latest, dq_future_count,
                CASE WHEN dq_latest IS NULL OR dq_latest < $cutoff OR dq_future_count > 0 THEN 1 ELSE 0 END AS dq_violations
            FROM ${cte("fresh")}
        """.trimIndent()
    }

    private fun timeBuckets(): String {
        val scope = request.scope ?: throw ValidationException("INVALID_SCOPE", "Time buckets require an explicit scope")
        val column = options.identifier("timestampColumn")
        if (column != scope.timestampColumn) throw ValidationException("INVALID_SCOPE", "Time bucket column must match scope column")
        val unit = options.choice("bucket", setOf("hour", "day"))
        val boundaries = bucketBoundaries(scope, unit)
        val prefix = scoped()
        val expected = boundaries.zipWithNext().joinToString(" UNION ALL ") { (start, end) ->
            "SELECT ${time(start, column)} AS dq_start, ${time(end, column)} AS dq_end"
        }
        val quotedCol = q(column)
        return """
            $prefix, ${cte("expected")} AS ($expected)
            SELECT COUNT(*) AS dq_target, COUNT(*) AS dq_evaluated,
                ${sum("NOT EXISTS (SELECT 1 FROM ${cte("data")} WHERE ${cte("data")}.$quotedCol >= ${cte("expected")}.dq_start AND ${cte("data")}.$quotedCol < ${cte("expected")}.dq_end)")} AS dq_violations
            FROM ${cte("expected")}
        """.trimIndent()
    }

    private fun bucketBoundaries(scope: ResolvedScope, unit: String): List<Instant> {
        var current = scope.from.atZone(scope.zone)
        val end = scope.toExclusive
        fun aligned(z: ZonedDateTime): Boolean =
            z.minute == 0 && z.second == 0 && z.nano == 0 && (unit == "hour" || z.hour == 0 || z == z.toLocalDate().atStartOfDay(z.zone))
        if (!aligned(current) || !aligned(end.atZone(scope.zone))) {
            throw ValidationException("INVALID_SCOPE", "Time bucket boundaries must align to the selected zone and bucket")
        }
        val result = mutableListOf(current.toInstant())
        while (current.toInstant() < end) {
            if (result.size > 512) throw ValidationException("UNSUPPORTED_CAPABILITY", "At most 512 expected buckets per validation are supported")
            current = if (unit == "hour") current.plusHours(1) else current.toLocalDate().plusDays(1).atStartOfDay(current.zone)
            result.add(current.toInstant())
        }
        if (result.last() != end || result.size < 2) throw ValidationException("INVALID_SCOPE", "Invalid time bucket interval")
        return result
    }

    private fun rolling(): String {
        val previous = options.integer("previousRows", 1, 100_000)
        val minimum = options.integer("minBaselineSamples", 1, previous, previous)
        val amountColumn = options.identifier("column")
        val column = q(amountColumn)
        val partitions = options.identifiers("partitionBy", required = false)
        val ordering = options.identifiers("orderBy")
        val partition = if (partitions.isEmpty()) "" else "PARTITION BY ${partitions.joinToString(", ") { groupKey(it) }} "
        val order = ordering.joinToString(", ") { name ->
            when {
                options.nativeSemantics -> q(name)
                kind(name) == SqlColumnKind.TEXT -> dialect.exactText(q(name))
                kind(name) != null -> q(name)
                else -> "${q(name)}, ${dialect.exactText(q(name))}"
            }
        }
        val duplicateKeys = (partitions + ordering).distinct().joinToString(", ") { groupKey(it) }
        val anyNull = ordering.joinToString(" OR ") { "${q(it)} IS NULL" }
        val frame = "$partition ORDER BY $order ROWS BETWEEN $previous PRECEDING AND 1 PRECEDING"
        val prefix = raw()
        val history = request.scope?.let { scope ->
            val timestamp = q(scope.timestampColumn)
            ", ${cte("history")} AS (SELECT * FROM ${cte("raw")} WHERE $timestamp < ${time(scope.toExclusive, scope.timestampColumn)} OR $timestamp IS NULL)"
        }.orEmpty()
        val historySource = if (history.isEmpty()) "${cte("raw")}" else "${cte("history")}"
        val target = request.scope?.let(::scopePredicate) ?: "1 = 1"
        val delta = "(dq_value * dq_samples - dq_baseline)"
        val verdict = anomalyVerdict(delta, "dq_baseline", "dq_value", "1")
        val deviation = observedDeviation(delta, "dq_baseline", amountColumn in integralColumns)
        val ifNull = if (nullFails) "'VIOLATION'" else "'IGNORED'"
        return """
            $prefix$history,
            ${cte("window")} AS (
                SELECT $column AS dq_value,
                    CASE WHEN ($target) THEN 1 ELSE 0 END AS dq_targeted,
                    CASE WHEN ($anyNull) OR COUNT(*) OVER (PARTITION BY $duplicateKeys) > 1 THEN 1 ELSE 0 END AS dq_bad_key,
                    COUNT($column) OVER ($frame) AS dq_samples,
                    SUM($column) OVER ($frame) AS dq_baseline
                FROM $historySource
            ),
            ${cte("flags")} AS (
                SELECT dq_targeted, dq_bad_key, dq_value, dq_baseline, dq_samples,
                    CASE WHEN dq_targeted = 0 THEN 'OUTSIDE'
                         WHEN dq_value IS NULL THEN $ifNull
                         WHEN dq_samples < $minimum THEN 'HISTORY'
                         ELSE $verdict END AS dq_state
                FROM ${cte("window")}
            )
            SELECT ${sum("dq_bad_key = 1")} AS dq_invalid,
                ${sum("dq_targeted = 1")} AS dq_target,
                ${sum("dq_targeted = 1 AND dq_state <> 'IGNORED'")} AS dq_eligible,
                ${sum("dq_state IN ('PASS', 'VIOLATION')")} AS dq_evaluated,
                ${sum("dq_state IN ('HISTORY', 'ZERO')")} AS dq_skipped,
                ${sum("dq_state = 'HISTORY'")} AS dq_history_missing,
                ${sum("dq_state = 'ZERO'")} AS dq_zero_baseline,
                ${sum("dq_state = 'VIOLATION'")} AS dq_violations,
                CASE WHEN ${sum("dq_targeted = 1 AND dq_state <> 'IGNORED'")} = 0 THEN 1 ELSE 0 END AS dq_no_data,
                MAX(CASE WHEN dq_targeted = 1 AND dq_samples >= $minimum
                    THEN $deviation ELSE NULL END) AS dq_max_deviation_percent
            FROM ${cte("flags")}
        """.trimIndent()
    }

    private fun previousPeriod(): String {
        val scope = request.scope ?: throw ValidationException("INVALID_SCOPE", "Previous period requires an explicit scope")
        if (scope.toExclusive > request.referenceTime) throw ValidationException("INVALID_SCOPE", "Current period must end at or before reference time")
        val prior = scope.from.minus(Duration.between(scope.from, scope.toExclusive))
        val inputColumn = options.optionalString("column")
        val timestamp = q(scope.timestampColumn)
        val groupBy = options.identifiers("groupBy", required = false)
        // Generated names are reserved for this derived table only. A source column
        // named dq_period, dq_input_0 or any other generated alias remains unambiguous.
        val inputAliases = (groupBy + listOfNotNull(inputColumn) + scope.timestampColumn)
            .distinct().mapIndexed { index, name -> name to "dq_input_$index" }.toMap()
        val projections = inputAliases.entries.joinToString(", ") { (name, alias) -> "${q(name)} AS $alias" }
        val column = inputColumn?.let(inputAliases::getValue) ?: "1"
        val group = if (groupBy.isEmpty()) "" else
            " GROUP BY " + groupBy.joinToString(", ") { groupKey(it, inputAliases.getValue(it)) }
        val aggregate = options.aggregate()
        val function = if (aggregate == "avg") "SUM" else aggregate.uppercase(java.util.Locale.ROOT)
        val prefix = raw()
        val currentBoundary = time(scope.from, scope.timestampColumn)
        val from = time(prior, scope.timestampColumn)
        val to = time(scope.toExclusive, scope.timestampColumn)
        val currentExpression = "CASE WHEN dq_period = 1 THEN $column ELSE NULL END"
        val previousExpression = "CASE WHEN dq_period = 0 THEN $column ELSE NULL END"
        val currentDenom = if (aggregate == "avg") "COUNT($currentExpression)" else "1"
        val previousDenom = if (aggregate == "avg") "COUNT($previousExpression)" else "1"
        val missingPrior = if (options.choice("missingBaselinePolicy", setOf("skip", "fail"), "skip") == "fail") "VIOLATION" else "HISTORY"
        val delta = "(dq_current * dq_previous_n - dq_previous * dq_current_n)"
        val baseline = "(dq_previous * dq_current_n)"
        val verdict = anomalyVerdict(delta, baseline, "dq_current", "dq_current_n")
        val deviation = observedDeviation(delta, baseline, aggregate == "count" || inputColumn in integralColumns)
        return """
            $prefix,
            ${cte("periods")} AS (
                SELECT $projections, CASE WHEN $timestamp >= $currentBoundary THEN 1 ELSE 0 END AS dq_period
                FROM ${cte("raw")} WHERE $timestamp >= $from AND $timestamp < $to
            ),
            ${cte("values")} AS (
                SELECT $function($currentExpression) AS dq_current,
                    $function($previousExpression) AS dq_previous,
                    $currentDenom AS dq_current_n, $previousDenom AS dq_previous_n,
                    ${sum("dq_period = 1")} AS dq_current_rows,
                    ${sum("dq_period = 0")} AS dq_previous_rows
                FROM ${cte("periods")}$group
            ),
            ${cte("flags")} AS (
                SELECT dq_current, dq_previous, dq_current_n, dq_previous_n, dq_current_rows, dq_previous_rows,
                    CASE WHEN dq_current_rows = 0 AND dq_previous_rows = 0 THEN 'EMPTY'
                         WHEN dq_current_rows = 0 THEN 'VIOLATION'
                         WHEN dq_previous_rows = 0 THEN '$missingPrior'
                         WHEN dq_current IS NULL OR dq_previous IS NULL OR dq_current_n = 0 OR dq_previous_n = 0 THEN 'EMPTY'
                         ELSE $verdict END AS dq_state
                FROM ${cte("values")}
            )
            SELECT ${sum("dq_current_rows > 0 OR dq_previous_rows > 0")} AS dq_target,
                ${sum("dq_current_rows > 0 OR dq_previous_rows > 0")} AS dq_eligible,
                ${sum("dq_state IN ('PASS', 'VIOLATION')")} AS dq_evaluated,
                ${sum("dq_state IN ('HISTORY', 'ZERO', 'EMPTY') AND (dq_current_rows > 0 OR dq_previous_rows > 0)")} AS dq_skipped,
                ${sum("dq_state = 'HISTORY'")} AS dq_history_missing,
                ${sum("dq_state = 'ZERO'")} AS dq_zero_baseline,
                ${sum("dq_state = 'VIOLATION'")} AS dq_violations,
                ${sum("dq_current_rows = 0 AND dq_previous_rows > 0")} AS dq_missing_current,
                CASE WHEN ${sum("dq_current_rows > 0 OR dq_previous_rows > 0")} = 0 THEN 1 ELSE 0 END AS dq_no_data,
                MAX(CASE WHEN dq_current_rows > 0 AND dq_previous_rows > 0
                    THEN $deviation ELSE NULL END) AS dq_max_deviation_percent
            FROM ${cte("flags")}
        """.trimIndent()
    }

    private fun observedDeviation(delta: String, baseline: String, integral: Boolean): String {
        val percentage = when {
            dialect.id == "h2" -> "CAST(100 AS DECIMAL(3,0))"
            // A scaled numerator gives Trino a fractional quotient for integral inputs.
            // DECIMAL inputs keep their native scale and integer headroom.
            dialect.id == "trino" && integral -> "CAST(100 AS DECIMAL(15,12))"
            else -> "100"
        }
        return "$percentage * ABS($delta) / NULLIF(ABS($baseline), 0)"
    }

    /**
     * delta and baseline share a denominator, so exact threshold comparisons can use
     * multiplication in place of rounding the average or dividing by the baseline.
     */
    private fun anomalyVerdict(delta: String, baseline: String, absolute: String, absoluteDenom: String): String {
        val direction = options.choice("direction", setOf("both", "above", "below"), "both")
        fun directionMagnitude(expression: String): String = when (direction) {
            "above" -> expression
            "below" -> "-($expression)"
            else -> "ABS($expression)"
        }
        val zero = when (options.choice("zeroBaselinePolicy", setOf("skip", "fail", "absolute"), "skip")) {
            "skip" -> "'ZERO'"
            "fail" -> "'VIOLATION'"
            else -> "CASE WHEN ${directionMagnitude(absolute)} >= ${decimalFactor(options.decimal("absoluteTolerance"))} * $absoluteDenom THEN 'VIOLATION' ELSE 'PASS' END"
        }
        val relative = "100 * ${directionMagnitude(delta)} >= ${decimalFactor(options.decimal("thresholdPercent"))} * ABS($baseline)"
        return "CASE WHEN $baseline = 0 THEN $zero WHEN $relative THEN 'VIOLATION' ELSE 'PASS' END"
    }

    private fun unexpectedRows(): String {
        val sql = options.string("sql")
        bindNative(sql, options.string("platform"), options.bindNames())
        if (rule.sampleLimit > 0) {
            val projections = rule.sampleColumns.mapIndexed { index, column -> "${q(column)} AS dq_sample_$index" }.joinToString(", ")
            return "SELECT COUNT(*) OVER () AS dq_violations, 1 AS dq_has_sample, $projections FROM ($sql) AS dq_violating LIMIT ${rule.sampleLimit}"
        }
        return "SELECT COUNT(*) AS dq_violations FROM ($sql) AS dq_violating"
    }
}
