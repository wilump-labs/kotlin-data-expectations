package io.github.kdataexpectations.core

import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.ceil

class Validator(
    private val sources: DataSourceRegistry,
    private val rules: RuleRegistry,
    private val configSource: ConfigSource,
) {
    fun validate(request: ValidationRequest): ValidationReport {
        val startedAt = Instant.now()
        val referenceTime = request.referenceTime.truncatedTo(ChronoUnit.MICROS)
        val deadline = Deadline(request.budget)
        val load = try {
            configSource.load(::validateConfiguration)
        } catch (error: Exception) {
            propagateCancellation(error)
            ConfigLoad(null, error.message ?: "Configuration load failed")
        }
        val snapshot = load.snapshot?.immutableCopy()
        val suite = snapshot?.suites?.firstOrNull { it.id == request.suiteId }
        val results = mutableListOf<RuleResult>()
        var adapter: DataPlatformAdapter? = null
        var consistency: ConsistencyEvidence? = null
        var platformVersion: String? = null
        var budgetEvidence: String? = null
        var scope: ResolvedScope? = null
        var executionError: String? = null
        var executionCode: String? = null
        try {
            if (snapshot == null) throw ValidationException("INVALID_CONFIG", "No valid configuration")
            validateConfiguration(snapshot)
            if (suite == null) throw ValidationException("UNKNOWN_SUITE", "Unknown suite: ${request.suiteId}")
            adapter = sources.get(suite.dataSource)
            val parameters = resolveParameters(suite, request.parameters)
            scope = resolveScope(suite.scope, parameters)
            val openingBudget = request.budget.copy(timeout = Duration.ofMillis(deadline.remaining().remainingMillis))
            val execution = ExecutionRequest(suite, scope, parameters, referenceTime, openingBudget)
            adapter.open(execution).use { context ->
                consistency = context.consistency
                platformVersion = context.platformVersion ?: adapter.descriptor.version
                budgetEvidence = context.budgetEvidence
                if (suite.consistency != context.consistency.mode) {
                    throw ValidationException("UNSUPPORTED_CONSISTENCY", "Adapter did not provide requested consistency")
                }
                val batchContext = (context as? SnapshotBatchRunContext)?.takeIf {
                    suite.consistency == ConsistencyMode.SNAPSHOT && suite.dataset is DatasetRef.Relation
                }
                var nextBatchIndex = 0
                var prefetched = emptyMap<String, PrefetchedMetrics>()
                for ((index, rule) in suite.rules.withIndex()) {
                    if (executionError != null) {
                        results.add(unexecuted(rule, "Execution context is no longer usable"))
                        continue
                    }
                    if (deadline.remainingOrNull() == null) {
                        executionError = "Suite deadline exceeded"
                        executionCode = "TIMEOUT"
                        results.add(unexecuted(rule, "Suite deadline exceeded"))
                        continue
                    }
                    if (batchContext != null && index >= nextBatchIndex) {
                        val operations = batchOperations(execution, index)
                        nextBatchIndex = index + operations.size.coerceAtLeast(1)
                        prefetched = if (operations.size > 1) executeBatch(operations, batchContext, deadline)
                        else emptyMap()
                    }
                    val result = executeRule(rule, execution, context, deadline, prefetched[rule.id])
                    results.add(result)
                    if (result.status == ValidationStatus.ERROR &&
                        result.code in setOf("TIMEOUT", "CONNECTION_ERROR", "CONNECTION", "CANCEL_UNCONFIRMED", "DEADLINE", "DEADLINE_EXCEEDED", "RESOURCE_ERROR", "SCHEMA_CHANGED")
                    ) {
                        executionError = result.reason
                        executionCode = result.code
                    }
                }
            }
            if (executionError == null && deadline.remainingOrNull() == null) {
                executionError = "Suite deadline exceeded during execution context cleanup"
                executionCode = "TIMEOUT"
            }
        } catch (error: Exception) {
            propagateCancellation(error)
            executionCode = (error as? ValidationException)?.code ?: "EXECUTION_ERROR"
            executionError = error.message?.takeIf(String::isNotBlank) ?: "Validation could not execute"
            suite?.rules?.drop(results.size)?.forEach { results.add(unexecuted(it, executionError!!)) }
        }
        return ValidationReport(
            request.runId, request.suiteId, snapshot?.hash, suite?.dataSource,
            adapter?.descriptor?.platform, startedAt, Instant.now(), referenceTime,
            results.toList(), load.error, executionError, executionCode,
            platformVersion ?: adapter?.descriptor?.version, consistency, scope, snapshot?.schemaVersion,
            request.budget, budgetEvidence,
        )
    }

    fun validateConfiguration(snapshot: ConfigSnapshot) {
        require(snapshot.schemaVersion == 1) { "Unsupported schemaVersion: ${snapshot.schemaVersion}" }
        require(snapshot.suites.isNotEmpty()) { "Configuration must contain at least one suite" }
        require(snapshot.suites.map { it.id }.distinct().size == snapshot.suites.size) { "Duplicate suite id" }
        snapshot.suites.forEach { suite ->
            require(suite.id.isNotBlank() && suite.dataSource.isNotBlank()) { "Suite id and source are required" }
            require(suite.rules.isNotEmpty()) { "Suite ${suite.id} contains no rules" }
            require(suite.rules.map { it.id }.distinct().size == suite.rules.size) { "Duplicate rule id in ${suite.id}" }
            val adapter = sources.get(suite.dataSource)
            when (val dataset = suite.dataset) {
                is DatasetRef.Relation -> require(dataset.relation.name.isNotBlank()) { "Relation name is required" }
                is DatasetRef.Query -> {
                    require(dataset.platform == adapter.descriptor.platform) { "Query platform mismatch" }
                    require(dataset.bind.all(suite.parameters::containsKey)) { "Query bind refers to an undeclared parameter" }
                    require(suite.consistency == ConsistencyMode.STATEMENT) { "Native queries require statement consistency" }
                }
            }
            suite.scope?.let {
                require(it.timestampColumn.isNotBlank())
                require(suite.parameters[it.fromParameter] == ParameterType.INSTANT &&
                    suite.parameters[it.toParameter] == ParameterType.INSTANT) {
                    "Scope bounds must reference declared instant parameters"
                }
                ZoneId.of(it.zone)
            }
            suite.rules.forEach { rule ->
                require(rule.id.isNotBlank() && rule.type.isNotBlank())
                require(rule.maxFailures == null || rule.maxFailures >= 0) { "maxFailures must be non-negative" }
                require(rule.maxFailureRatio == null ||
                    rule.maxFailureRatio in BigDecimal.ZERO..BigDecimal.ONE) { "maxFailureRatio must be between 0 and 1" }
                require(rule.sampleLimit in 0..20) { "sampleLimit must be between 0 and 20" }
                require(rule.sampleLimit == 0 || rule.sampleColumns.isNotEmpty()) {
                    "Samples require an explicit column projection"
                }
                require(rule.sampleColumns.size <= 20 &&
                    rule.sampleColumns.distinct().size == rule.sampleColumns.size &&
                    rule.sampleColumns.all { it.isNotBlank() && it != "*" && it.none(Char::isISOControl) }) {
                    "Invalid sample column projection"
                }
                rules.get(rule.type).validateForSuite(rule, suite)
                if (rule.type == "unexpected_rows") {
                    require(suite.consistency == ConsistencyMode.STATEMENT) { "Native rules require statement consistency" }
                    require(rule.options["platform"] == adapter.descriptor.platform) { "Native rule platform mismatch" }
                    val bind = rule.options["bind"] as? List<*> ?: emptyList<Any?>()
                    require(bind.all { it is String && suite.parameters.containsKey(it) }) { "Native bind refers to an undeclared parameter" }
                }
            }
            adapter.validateConfiguration(suite)
        }
    }

    private fun batchOperations(execution: ExecutionRequest, index: Int): List<PlanOperation> = buildList {
        val specs = execution.suite.rules
        for (offset in index until minOf(specs.size, index + SnapshotBatchRunContext.MAX_OPERATIONS)) {
            val rule = specs[offset]
            val provider = rules.get(rule.type) as? SnapshotBatchRuleProvider ?: break
            val operation = try {
                provider.batchOperation(rule, execution)
            } catch (error: Exception) {
                propagateCancellation(error)
                null // Let standalone planning report this rule's failure in its original order.
            } ?: break
            if (operation.rule != rule || operation.request != execution || operation.native != null) break
            add(operation)
        }
    }

    private data class PrefetchedMetrics(
        val executionIds: List<String>,
        val started: Long,
        val result: Result<QueryResult>? = null,
    )

    private fun executeBatch(
        operations: List<PlanOperation>,
        context: SnapshotBatchRunContext,
        deadline: Deadline,
    ): Map<String, PrefetchedMetrics> {
        val started = System.nanoTime()
        val executionIds = mutableListOf<String>()
        return try {
            val batch = context.compileBatch(operations) ?: return emptyMap()
            if (batch.query.nativeSql || batch.query.shape != ResultShape.ROWS ||
                batch.resultColumns.size != operations.size) {
                throw ValidationException("INVALID_RESULT", "Batch must return one scalar projection per rule")
            }
            val result = executeQuery(batch.query, context, deadline, executionIds)
            val labels = batch.resultColumns.flatMap { it.keys }
            val row = result.rows.singleOrNull()
            if (row == null || row.keys != labels.toSet() || labels.size != result.columns.size ||
                labels.toSet() != result.columns.toSet()) {
                throw ValidationException("INVALID_RESULT", "Batch query returned unexpected metric columns or rows")
            }
            operations.zip(batch.resultColumns).associate { (operation, columns) ->
                val values = columns.entries.associate { (label, metric) -> metric to row.getValue(label) }
                val projection = QueryResult(listOf(values), columns.values.toList())
                operation.rule.id to PrefetchedMetrics(executionIds.toList(), started, Result.success(projection))
            }
        } catch (error: Exception) {
            propagateCancellation(error)
            val failureCode = (error as? ValidationException)?.code
            if (failureCode in setOf("QUERY_ERROR", "INVALID_RESULT", "UNSUPPORTED_TYPE", "RESULT_LIMIT_EXCEEDED") &&
                error.suppressed.isEmpty()) {
                // A statement-local failure can be isolated by retrying the original queries in the same snapshot.
                operations.associate { it.rule.id to PrefetchedMetrics(executionIds.toList(), started) }
            } else {
                mapOf(operations.first().rule.id to PrefetchedMetrics(executionIds.toList(), started, Result.failure(error)))
            }
        }
    }

    private fun executeRule(
        rule: RuleSpec,
        execution: ExecutionRequest,
        context: RunContext,
        deadline: Deadline,
        prefetched: PrefetchedMetrics?,
    ): RuleResult {
        val started = prefetched?.started ?: System.nanoTime()
        val executionIds = prefetched?.executionIds.orEmpty().toMutableList()
        var effectiveTarget = (execution.suite.dataset as? DatasetRef.Relation)?.relation?.let {
            listOfNotNull(it.catalog, it.schema, it.name).joinToString(".")
        }
        var scopeApplication = "AUTO"
        return try {
            val provider = rules.get(rule.type)
            val queryResults = prefetched?.result?.getOrThrow()?.let(::listOf) ?: run {
                val operations = provider.planOperations(rule, execution)
                if (operations.isEmpty() || operations.size > 100 || operations.any { it.request != execution }) {
                    throw ValidationException("INVALID_PLAN", "Rule must use the active dataset, scope and parameters")
                }
                if (operations.size > 1 && execution.suite.consistency == ConsistencyMode.STATEMENT) {
                    throw ValidationException("UNSUPPORTED_CONSISTENCY", "Multi-operation rules require snapshot consistency")
                }
                operations.map { operation ->
                    val customTarget = operation.native?.effectiveTarget ?: if (operation.rule.type == "unexpected_rows") {
                        operation.rule.options["effectiveTarget"] as? String
                    } else null
                    if (customTarget != null) {
                        effectiveTarget = customTarget
                        scopeApplication = "CUSTOM"
                    }
                    if (operation.native != null && execution.suite.consistency != ConsistencyMode.STATEMENT) {
                        throw ValidationException("UNSUPPORTED_CONSISTENCY", "Native plans require statement consistency")
                    }
                    val query = context.compile(operation)
                    if (query.nativeSql && context.consistency.mode != ConsistencyMode.STATEMENT) {
                        throw ValidationException("UNSUPPORTED_CONSISTENCY", "Native SQL requires statement consistency")
                    }
                    executeQuery(query, context, deadline, executionIds)
                }
            }
            val outcome = provider.evaluateOperations(rule, queryResults)
            deadline.remaining()
            if (outcome.samples.size > rule.sampleLimit ||
                outcome.samples.any { row -> row.keys.any { it !in rule.sampleColumns } }) {
                throw ValidationException("INVALID_RESULT", "Rule returned samples outside its configured projection")
            }
            val (status, decisionReason) = evaluateStatus(rule, outcome)
            RuleResult(rule.id, rule.type, status, rule.severity, outcome.violations,
                outcome.targetCount, outcome.eligibleCount, outcome.evaluatedCount, outcome.skippedCount,
                outcome.observed, expectedOptions(rule),
                outcome.reason?.takeIf(String::isNotBlank) ?: decisionReason,
                durationMillis = elapsed(started), executionId = executionIds.lastOrNull(),
                executionIds = executionIds.toList(), effectiveTarget = effectiveTarget,
                scopeApplication = scopeApplication,
                samples = outcome.samples)
        } catch (error: Exception) {
            propagateCancellation(error)
            RuleResult(rule.id, rule.type, ValidationStatus.ERROR, rule.severity,
                expected = expectedOptions(rule),
                reason = error.message?.takeIf(String::isNotBlank) ?: "Rule execution failed",
                code = (error as? ValidationException)?.code ?: "RULE_ERROR",
                durationMillis = elapsed(started), executionId = executionIds.lastOrNull(),
                executionIds = executionIds.toList(), effectiveTarget = effectiveTarget,
                scopeApplication = scopeApplication)
        }
    }

    private fun executeQuery(
        query: CompiledPlan,
        context: RunContext,
        deadline: Deadline,
        executionIds: MutableList<String>,
    ): QueryResult = context.start(query, deadline.remaining()).use { handle ->
        try {
            handle.awaitOutcome(deadline.remaining()).also { deadline.remaining() }
        } catch (error: Exception) {
            if (handle.terminalStatus() in setOf(TerminalStatus.RUNNING, TerminalStatus.UNKNOWN)) {
                try { handle.requestCancel() } catch (_: Exception) { /* original error is retained */ }
            }
            throw error
        } finally {
            executionIds.add(handle.executionId)
        }
    }

    private fun expectedOptions(rule: RuleSpec): Map<String, Any?> = buildMap {
        putAll(rule.options.filterKeys { it !in setOf("sql", "bind", "maxFailures", "maxFailureRatio") })
        put("nullPolicy", rule.nullPolicy.name.lowercase(Locale.ROOT))
        put("noDataPolicy", rule.noDataPolicy.name.lowercase(Locale.ROOT))
        rule.maxFailureRatio?.let { put("maxFailureRatio", it) }
        val failureLimit = rule.maxFailures ?: if (rule.maxFailureRatio == null) 0L else null
        failureLimit?.let { put("maxFailures", it) }
    }

    private fun evaluateStatus(rule: RuleSpec, outcome: RuleOutcome): Pair<ValidationStatus, String> {
        val defaultStrict = rule.maxFailures == null && rule.maxFailureRatio == null
        val countViolation = rule.maxFailures?.let { outcome.violations > it } ?: (defaultStrict && outcome.violations > 0)
        val ratioViolation = rule.maxFailureRatio?.let { ratio ->
            val count = outcome.eligibleCount ?: throw ValidationException("UNSUPPORTED_RATIO", "Rule has no eligible count")
            count > 0 && BigDecimal.valueOf(outcome.violations) > ratio.multiply(BigDecimal.valueOf(count))
        } ?: false
        val insufficient = outcome.noData || outcome.skippedCount > 0 ||
            (rule.maxFailureRatio != null && outcome.eligibleCount == 0L)
        val violationReason = when {
            countViolation && ratioViolation -> "Failure count and ratio exceed their limits"
            countViolation -> "Failure count exceeds its limit"
            ratioViolation -> "Failure ratio exceeds its limit"
            insufficient && rule.noDataPolicy == NoDataPolicy.FAIL -> "Insufficient data and noDataPolicy is fail"
            else -> null
        }
        if (violationReason != null) {
            return (if (rule.severity == Severity.WARNING) ValidationStatus.WARN else ValidationStatus.FAIL) to violationReason
        }
        return if (insufficient) ValidationStatus.SKIPPED to "Insufficient data to complete evaluation"
        else ValidationStatus.PASS to "Rule conditions are satisfied"
    }

    private fun unexecuted(rule: RuleSpec, reason: String) =
        RuleResult(rule.id, rule.type, ValidationStatus.SKIPPED, rule.severity,
            expected = expectedOptions(rule), reason = reason, code = "NOT_EXECUTED")

    private fun resolveParameters(suite: SuiteSpec, values: Map<String, Any?>): Map<String, BoundValue> {
        if (suite.parameters.keys != values.keys) {
            throw ValidationException("INVALID_PARAMETERS", "Expected parameters: ${suite.parameters.keys.sorted()}")
        }
        return suite.parameters.mapValues { (name, type) ->
            val value = values[name]
            try {
                BoundValue(when (type) {
                    ParameterType.INSTANT -> when (value) {
                        is Instant -> value
                        is String -> Instant.parse(value)
                        else -> error("Expected instant")
                    }.also { require(it.nano % 1_000 == 0) { "Instant exceeds microsecond precision" } }
                    ParameterType.STRING -> value as String
                    ParameterType.INTEGER -> when (value) {
                        is Byte, is Short, is Int, is Long -> (value as Number).toLong()
                        is BigInteger -> value.longValueExact()
                        else -> error("Expected integer")
                    }
                    ParameterType.DECIMAL -> when (value) {
                        is BigDecimal -> value
                        is BigInteger -> value.toBigDecimal()
                        is Byte, is Short, is Int, is Long -> BigDecimal(value.toString())
                        is String -> value.toBigDecimal()
                        else -> error("Expected exact decimal")
                    }
                    ParameterType.BOOLEAN -> value as Boolean
                    ParameterType.DATE -> when (value) {
                        is LocalDate -> value
                        is String -> LocalDate.parse(value)
                        else -> error("Expected date")
                    }
                    ParameterType.LOCAL_DATE_TIME -> when (value) {
                        is LocalDateTime -> value
                        is String -> LocalDateTime.parse(value)
                        else -> error("Expected local date-time")
                    }.also { require(it.nano % 1_000 == 0) { "Local date-time exceeds microsecond precision" } }
                }, type)
            } catch (error: Exception) {
                throw ValidationException("INVALID_PARAMETERS", "Parameter $name does not match $type")
            }
        }
    }

    private fun resolveScope(spec: ScopeSpec?, parameters: Map<String, BoundValue>): ResolvedScope? {
        if (spec == null) return null
        val from = parameters[spec.fromParameter]?.value as? Instant
        val to = parameters[spec.toParameter]?.value as? Instant
        if (from == null || to == null || from >= to) {
            throw ValidationException("INVALID_SCOPE", "Scope requires an increasing instant range")
        }
        return ResolvedScope(spec.timestampColumn, from, to, ZoneId.of(spec.zone))
    }

    private fun propagateCancellation(error: Exception) {
        if (error is InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        }
        if (error is CancellationException) throw error
    }

    private fun elapsed(started: Long) = (System.nanoTime() - started) / 1_000_000

    private class Deadline(private val budget: RunBudget) {
        private val expires = System.nanoTime() + budget.timeout.toNanos()
        fun remainingOrNull(): RemainingBudget? {
            val nanos = expires - System.nanoTime()
            if (nanos <= 0) return null
            val millis = maxOf(1, nanos / 1_000_000)
            val seconds = ceil(minOf(nanos, budget.statementTimeout.toNanos()) / 1_000_000_000.0)
                .toInt().coerceAtLeast(1)
            return RemainingBudget(millis, seconds)
        }
        fun remaining(): RemainingBudget = remainingOrNull()
            ?: throw ValidationException("TIMEOUT", "Suite deadline exceeded")
    }
}
