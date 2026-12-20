package io.github.kdataexpectations.core

import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.Collections

enum class ValidationStatus { PASS, WARN, FAIL, ERROR, SKIPPED }
enum class Severity { WARNING, ERROR }
enum class NullPolicy { IGNORE, FAIL }
enum class NoDataPolicy { SKIP, FAIL }
enum class ConsistencyMode { SNAPSHOT, STATEMENT }
enum class ParameterType { INSTANT, STRING, INTEGER, DECIMAL, BOOLEAN, DATE, LOCAL_DATE_TIME }

data class RelationRef(val name: String, val schema: String? = null, val catalog: String? = null)

sealed interface DatasetRef {
    data class Relation(val relation: RelationRef) : DatasetRef
    data class Query(val platform: String, val sql: String, val bind: List<String> = emptyList()) : DatasetRef
}

data class ScopeSpec(
    val timestampColumn: String,
    val fromParameter: String,
    val toParameter: String,
    val zone: String = "UTC",
)

data class ResolvedScope(
    val timestampColumn: String,
    val from: Instant,
    val toExclusive: Instant,
    val zone: ZoneId,
)

data class RuleSpec(
    val id: String,
    val type: String,
    val options: Map<String, Any?> = emptyMap(),
    val severity: Severity = Severity.ERROR,
    val nullPolicy: NullPolicy = NullPolicy.IGNORE,
    val noDataPolicy: NoDataPolicy = NoDataPolicy.SKIP,
    val maxFailures: Long? = null,
    val maxFailureRatio: BigDecimal? = null,
    val sampleLimit: Int = 0,
    val sampleColumns: List<String> = emptyList(),
)

data class SuiteSpec(
    val id: String,
    val dataSource: String,
    val dataset: DatasetRef,
    val rules: List<RuleSpec>,
    val scope: ScopeSpec? = null,
    val parameters: Map<String, ParameterType> = emptyMap(),
    val consistency: ConsistencyMode = ConsistencyMode.SNAPSHOT,
)

data class RunBudget(
    val timeout: Duration = Duration.ofSeconds(120),
    val statementTimeout: Duration = Duration.ofSeconds(30),
    val required: Boolean = false,
) {
    init {
        require(!timeout.isZero && !timeout.isNegative && timeout <= Duration.ofDays(1))
        require(!statementTimeout.isZero && !statementTimeout.isNegative && statementTimeout <= Duration.ofDays(1))
    }
}

data class RemainingBudget(val remainingMillis: Long, val statementTimeoutSeconds: Int)

data class ValidationRequest(
    val suiteId: String,
    val parameters: Map<String, Any?> = emptyMap(),
    val referenceTime: Instant = Instant.now(),
    val budget: RunBudget = RunBudget(),
    val runId: String = UUID.randomUUID().toString(),
)

data class ConfigSnapshot(val suites: List<SuiteSpec>, val hash: String, val schemaVersion: Int = 1)
data class ConfigLoad(val snapshot: ConfigSnapshot?, val error: String? = null)

fun interface ConfigSource {
    fun load(validate: (ConfigSnapshot) -> Unit): ConfigLoad
}

class StaticConfigSource(snapshot: ConfigSnapshot) : ConfigSource {
    private val snapshot = snapshot.immutableCopy()
    override fun load(validate: (ConfigSnapshot) -> Unit): ConfigLoad = try {
        validate(snapshot)
        ConfigLoad(snapshot)
    } catch (error: IllegalArgumentException) {
        ConfigLoad(null, error.message ?: "Invalid configuration")
    } catch (error: ValidationException) {
        ConfigLoad(null, error.message ?: "Invalid configuration")
    }
}

class ValidationException(val code: String, message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

class ValidationFailedException(val report: ValidationReport) :
    IllegalStateException("Validation ${report.suiteId} ended with ${report.status}")

data class RuleOutcome(
    val violations: Long = 0,
    val targetCount: Long? = null,
    val eligibleCount: Long? = null,
    val evaluatedCount: Long? = null,
    val skippedCount: Long = 0,
    val observed: Map<String, Any?> = emptyMap(),
    val reason: String? = null,
    val noData: Boolean = false,
    val samples: List<Map<String, Any?>> = emptyList(),
) {
    init {
        require(violations >= 0 && skippedCount >= 0)
        require(listOfNotNull(targetCount, eligibleCount, evaluatedCount).all { it >= 0 })
    }
}

data class RuleResult(
    val id: String,
    val type: String,
    val status: ValidationStatus,
    val severity: Severity,
    val violations: Long = 0,
    val targetCount: Long? = null,
    val eligibleCount: Long? = null,
    val evaluatedCount: Long? = null,
    val skippedCount: Long = 0,
    val observed: Map<String, Any?> = emptyMap(),
    val expected: Map<String, Any?> = emptyMap(),
    val reason: String? = null,
    val code: String? = null,
    val durationMillis: Long = 0,
    val executionId: String? = null,
    val executionIds: List<String> = emptyList(),
    val effectiveTarget: String? = null,
    val scopeApplication: String = "AUTO",
    val samples: List<Map<String, Any?>> = emptyList(),
)

data class ValidationReport(
    val runId: String,
    val suiteId: String,
    val configHash: String?,
    val sourceId: String?,
    val platform: String?,
    val startedAt: Instant,
    val finishedAt: Instant,
    val referenceTime: Instant,
    val results: List<RuleResult>,
    val configError: String? = null,
    val executionError: String? = null,
    val executionErrorCode: String? = null,
    val platformVersion: String? = null,
    val consistency: ConsistencyEvidence? = null,
    val scope: ResolvedScope? = null,
    val configVersion: Int? = null,
    val requestedBudget: RunBudget? = null,
    val budgetEvidence: String? = null,
) {
    val configStale: Boolean get() = configError != null && configHash != null
    val status: ValidationStatus
        get() = when {
            configError != null || executionError != null || results.any { it.status == ValidationStatus.ERROR } ->
                ValidationStatus.ERROR
            results.any { it.status == ValidationStatus.FAIL } -> ValidationStatus.FAIL
            results.any { it.status == ValidationStatus.WARN } -> ValidationStatus.WARN
            results.any { it.status == ValidationStatus.SKIPPED } || results.isEmpty() -> ValidationStatus.SKIPPED
            else -> ValidationStatus.PASS
        }

    val statusCounts: Map<ValidationStatus, Int>
        get() = ValidationStatus.entries.associateWith { status -> results.count { it.status == status } }

    fun requireSuccessful(allowWarnings: Boolean = true, allowSkipped: Boolean = false): ValidationReport {
        val allowed = buildSet {
            add(ValidationStatus.PASS)
            if (allowWarnings) add(ValidationStatus.WARN)
            if (allowSkipped) add(ValidationStatus.SKIPPED)
        }
        if (status !in allowed || results.any { it.status !in allowed }) throw ValidationFailedException(this)
        return this
    }
}

internal fun ConfigSnapshot.immutableCopy(): ConfigSnapshot = copy(
    suites = Collections.unmodifiableList(suites.map { suite ->
        val dataset = when (val original = suite.dataset) {
            is DatasetRef.Query -> original.copy(bind = Collections.unmodifiableList(original.bind.toList()))
            is DatasetRef.Relation -> original
        }
        suite.copy(
            dataset = dataset,
            parameters = Collections.unmodifiableMap(suite.parameters.toMap()),
            rules = Collections.unmodifiableList(suite.rules.map { rule ->
                rule.copy(
                    options = Collections.unmodifiableMap(rule.options.mapValues { freezeValue(it.value) }),
                    sampleColumns = Collections.unmodifiableList(rule.sampleColumns.toList()),
                )
            }),
        )
    }),
)

private fun freezeValue(value: Any?): Any? = when (value) {
    is List<*> -> Collections.unmodifiableList(value.map(::freezeValue))
    is Map<*, *> -> Collections.unmodifiableMap(value.mapValues { freezeValue(it.value) })
    else -> value
}
