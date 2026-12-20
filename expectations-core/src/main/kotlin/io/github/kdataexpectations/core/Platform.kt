package io.github.kdataexpectations.core

import java.time.Instant

data class AdapterDescriptor(val platform: String, val version: String)
data class ConsistencyEvidence(val mode: ConsistencyMode, val details: String)
data class BoundValue(val value: Any?, val type: ParameterType? = null)
enum class ResultShape { ROWS, METADATA }
enum class TerminalStatus { RUNNING, SUCCEEDED, FAILED, CANCELLED, UNKNOWN }

data class ExecutionRequest(
    val suite: SuiteSpec,
    val scope: ResolvedScope?,
    val parameters: Map<String, BoundValue>,
    val referenceTime: Instant,
    val budget: RunBudget,
)

data class NativeQueryPlan(
    val platform: String,
    val sql: String,
    val bind: List<String>,
    val effectiveTarget: String,
    val shape: ResultShape = ResultShape.ROWS,
    val boundValues: List<BoundValue>? = null,
) {
    init {
        require(platform.isNotBlank() && sql.isNotBlank() && effectiveTarget.isNotBlank())
        require(boundValues == null || bind.isEmpty()) { "Use named or direct bound values, not both" }
    }
}

data class PlanOperation(
    val rule: RuleSpec,
    val request: ExecutionRequest,
    val native: NativeQueryPlan? = null,
)

data class CompiledPlan(
    val sql: String,
    val bindings: List<BoundValue> = emptyList(),
    val shape: ResultShape = ResultShape.ROWS,
    val nativeSql: Boolean = false,
)

data class QueryResult(val rows: List<Map<String, Any?>>, val columns: List<String>)

interface DataPlatformAdapter {
    val descriptor: AdapterDescriptor
    fun validateConfiguration(suite: SuiteSpec) = Unit
    fun open(request: ExecutionRequest): RunContext
}

interface RunContext : AutoCloseable {
    val consistency: ConsistencyEvidence
    val platformVersion: String? get() = null
    val budgetEvidence: String? get() = null
    fun compile(operation: PlanOperation): CompiledPlan
    fun start(query: CompiledPlan, budget: RemainingBudget): ExecutionHandle
}

/** Optional optimization for adjacent, independent scalar rules over one pinned snapshot. */
interface SnapshotBatchRunContext : RunContext {
    /** Returns null when any operation in the batch requires separate execution. */
    fun compileBatch(operations: List<PlanOperation>): CompiledBatch?

    companion object {
        const val MAX_OPERATIONS = 16
    }
}

/** For each operation, maps result column labels to the labels of its standalone query. */
data class CompiledBatch(val query: CompiledPlan, val resultColumns: List<Map<String, String>>)

interface ExecutionHandle : AutoCloseable {
    val executionId: String
    fun awaitOutcome(budget: RemainingBudget): QueryResult
    fun requestCancel(): Boolean
    fun terminalStatus(): TerminalStatus
}

interface RuleProvider {
    val type: String
    fun validate(rule: RuleSpec)
    fun validateForSuite(rule: RuleSpec, suite: SuiteSpec) = validate(rule)
    fun plan(rule: RuleSpec, request: ExecutionRequest): PlanOperation = PlanOperation(rule, request)
    fun evaluate(rule: RuleSpec, result: QueryResult): RuleOutcome

    fun planOperations(rule: RuleSpec, request: ExecutionRequest): List<PlanOperation> =
        listOf(plan(rule, request))

    fun evaluateOperations(rule: RuleSpec, results: List<QueryResult>): RuleOutcome =
        evaluate(rule, results.single())
}

interface SnapshotBatchRuleProvider : RuleProvider {
    /** Supplies the same scalar operation as standalone planning, without side effects. */
    fun batchOperation(rule: RuleSpec, request: ExecutionRequest): PlanOperation?
}

class DataSourceRegistry private constructor(private val sources: Map<String, DataPlatformAdapter>) {
    fun get(id: String): DataPlatformAdapter = sources[id]
        ?: throw ValidationException("UNKNOWN_SOURCE", "Unknown data source: $id")

    companion object {
        fun of(vararg sources: Pair<String, DataPlatformAdapter>): DataSourceRegistry {
            require(sources.all { it.first.isNotBlank() })
            require(sources.map { it.first }.distinct().size == sources.size) { "Duplicate data source id" }
            return DataSourceRegistry(sources.toMap())
        }
    }
}

class RuleRegistry private constructor(private val providers: Map<String, RuleProvider>) {
    fun get(type: String): RuleProvider = providers[type]
        ?: throw ValidationException("UNKNOWN_RULE", "Unknown rule type: $type")

    companion object {
        fun of(providers: List<RuleProvider>): RuleRegistry {
            require(providers.all { it.type.isNotBlank() })
            require(providers.map { it.type }.distinct().size == providers.size) { "Duplicate rule type" }
            return RuleRegistry(providers.associateBy { it.type })
        }
    }
}
