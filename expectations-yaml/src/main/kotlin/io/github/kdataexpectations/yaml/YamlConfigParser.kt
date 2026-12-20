package io.github.kdataexpectations.yaml

import io.github.kdataexpectations.core.*
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.AbstractConstruct
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.MarkedYAMLException
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.Tag
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Collections
import java.util.Locale

object YamlConfigParser {
    const val MAX_CONFIG_BYTES = 1024 * 1024

    fun parse(bytes: ByteArray): ConfigSnapshot {
        require(bytes.size <= MAX_CONFIG_BYTES) { "YAML exceeds 1 MiB configuration limit" }
        val loader = LoaderOptions().apply {
            isAllowDuplicateKeys = false
            maxAliasesForCollections = 0
            nestingDepthLimit = 40
            codePointLimit = MAX_CONFIG_BYTES
        }
        val tree = try {
            Yaml(DecimalConstructor(loader)).load<Any?>(ByteArrayInputStream(bytes))
        } catch (error: MarkedYAMLException) {
            throw IllegalArgumentException("Invalid YAML at line ${error.problemMark.line + 1}", error)
        } catch (error: RuntimeException) {
            throw IllegalArgumentException("Invalid YAML configuration", error)
        }

        val root = objectMap(tree, "root")
        root.only("schemaVersion", "suites")
        val version = root.integer("schemaVersion")
        require(version == 1L) { "Unsupported schemaVersion: $version" }
        val suites = root.list("suites").mapIndexed { index, item -> suite(objectMap(item, "suites[$index]")) }
        require(suites.isNotEmpty()) { "At least one suite is required" }
        require(suites.map { it.id }.distinct().size == suites.size) { "Duplicate suite id" }
        return ConfigSnapshot(frozenList(suites), digest(bytes), version.toInt())
    }

    fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun suite(value: Fields): SuiteSpec {
        value.only("id", "dataSource", "dataset", "parameters", "scope", "consistency", "checks")
        val dataset = dataset(value.map("dataset"))
        val params = value.optionalMap("parameters")?.values?.mapValues { (name, value) ->
            require(name.isNotBlank()) { "Parameter name must not be empty" }
            val definition = objectMap(value, "parameters.$name")
            definition.only("type")
            enum<ParameterType>(definition.string("type"), "parameter type")
        } ?: emptyMap()
        val scope = value.optionalMap("scope")?.let { scope ->
            scope.only("timestampColumn", "from", "toExclusive", "zone")
            val from = scope.map("from").parameter()
            val to = scope.map("toExclusive").parameter()
            require(from != to) { "Scope endpoints must use distinct parameters" }
            require(params[from] == ParameterType.INSTANT && params[to] == ParameterType.INSTANT) {
                "Scope endpoints must reference declared instant parameters"
            }
            val zone = scope.optionalString("zone") ?: "UTC"
            require(runCatching { ZoneId.of(zone) }.isSuccess) { "Unknown scope zone: $zone" }
            ScopeSpec(scope.string("timestampColumn"), from, to, zone)
        }
        if (dataset is DatasetRef.Query) {
            require(dataset.bind.all { it in params }) { "Query bind parameter is not declared" }
        }
        val rules = value.list("checks").mapIndexed { index, rule -> rule(objectMap(rule, "checks[$index]"), params) }
        require(rules.isNotEmpty()) { "At least one check is required" }
        require(rules.map { it.id }.distinct().size == rules.size) { "Duplicate check id" }
        return SuiteSpec(
            value.string("id"),
            value.string("dataSource"),
            dataset,
            frozenList(rules),
            scope,
            frozenMap(params),
            enum(value.optionalString("consistency") ?: "snapshot", "consistency"),
        )
    }

    private fun dataset(fields: Fields): DatasetRef {
        fields.only("relation", "query")
        val relation = fields.optionalMap("relation")
        val query = fields.optionalMap("query")
        require((relation == null) != (query == null)) { "Dataset requires exactly one relation or query" }
        if (relation != null) {
            relation.only("name", "schema", "catalog")
            return DatasetRef.Relation(RelationRef(relation.string("name"), relation.optionalString("schema"), relation.optionalString("catalog")))
        }
        query!!
        query.only("platform", "sql", "bind")
        return DatasetRef.Query(query.string("platform"), query.string("sql"), frozenList(query.optionalStrings("bind")))
    }

    private fun rule(value: Fields, parameters: Map<String, ParameterType>): RuleSpec {
        val common = setOf("id", "type", "severity", "nullPolicy", "noDataPolicy", "maxFailures", "maxFailureRatio", "sampleLimit", "sampleColumns")
        val options = value.values.filterKeys { it !in common }.mapValues { normalize(it.value) }
        val type = value.string("type")
        if (type == "unexpected_rows") {
            val bindings = value.optionalStrings("bind")
            require(bindings.all { it in parameters }) { "Custom SQL bind parameter is not declared" }
        }
        val maxFailures = value.optionalInteger("maxFailures")
        val maxFailureRatio = if ("maxFailureRatio" in value.values) value.values["maxFailureRatio"].let {
            require(it is Number) { "maxFailureRatio must be numeric" }
            BigDecimal(it.toString())
        } else null
        require(maxFailures == null || maxFailures >= 0) { "maxFailures must be non-negative" }
        require(maxFailureRatio == null || maxFailureRatio in BigDecimal.ZERO..BigDecimal.ONE) {
            "maxFailureRatio must be between zero and one"
        }
        val sampleLimit = value.optionalInteger("sampleLimit") ?: 0
        val sampleColumns = value.optionalStrings("sampleColumns")
        require(sampleLimit in 0L..20L) { "sampleLimit must be between zero and 20" }
        require(sampleLimit == 0L || sampleColumns.isNotEmpty()) { "Sampling requires explicit sampleColumns" }
        require(sampleColumns.distinct().size == sampleColumns.size && sampleColumns.none { '*' in it }) {
            "Sample columns must be unique explicit identifiers"
        }
        val noData = value.optionalString("noDataPolicy")?.lowercase(Locale.ROOT) ?: "skip"
        return RuleSpec(
            value.string("id"),
            type,
            frozenMap(options),
            enum(value.optionalString("severity") ?: "error", "severity"),
            enum(value.optionalString("nullPolicy") ?: "ignore", "nullPolicy"),
            enum(if (noData == "skipped") "skip" else noData, "noDataPolicy"),
            maxFailures,
            maxFailureRatio,
            sampleLimit.toInt(),
            frozenList(sampleColumns),
        )
    }

    private class DecimalConstructor(options: LoaderOptions) : SafeConstructor(options) {
        override fun flattenMapping(node: MappingNode, forceStringKeys: Boolean) {
            require(!node.isMerged) { "YAML merge keys are not supported" }
            super.flattenMapping(node, forceStringKeys)
        }

        init {
            yamlConstructors[Tag.FLOAT] = object : AbstractConstruct() {
                override fun construct(node: Node): Any = BigDecimal((node as ScalarNode).value.replace("_", ""))
            }
        }
    }

    private fun normalize(item: Any?): Any? = when (item) {
        null, is String, is Boolean, is Int, is Long, is BigInteger, is BigDecimal -> item
        is List<*> -> frozenList(item.map(::normalize))
        is Map<*, *> -> frozenMap(objectMap(item, "rule option").values.mapValues { normalize(it.value) })
        else -> throw IllegalArgumentException("Unsupported YAML scalar or collection type: ${item.javaClass.simpleName}")
    }

    private fun objectMap(item: Any?, name: String): Fields {
        require(item is Map<*, *>) { "$name must be an object" }
        require(item.keys.all { it is String }) { "$name must contain string keys" }
        return Fields(name, item.entries.associate { (key, value) -> key as String to value })
    }

    private class Fields(private val name: String, val values: Map<String, Any?>) {
        fun only(vararg keys: String) {
            val unknown = values.keys - keys.toSet()
            require(unknown.isEmpty()) { "Unknown $name fields: ${unknown.joinToString()}" }
        }

        fun string(key: String): String = optionalString(key) ?: throw IllegalArgumentException("Missing $name.$key")
        fun optionalString(key: String): String? {
            if (!values.containsKey(key)) return null
            val value = values[key]
            require(value is String && value.isNotBlank()) { "$name.$key must be a non-blank string" }
            return value
        }

        fun list(key: String): List<*> {
            val value = values[key]
            require(value is List<*>) { "$name.$key must be a list" }
            return value
        }

        fun optionalStrings(key: String): List<String> {
            if (!values.containsKey(key)) return emptyList()
            return list(key).map { value ->
                require(value is String && value.isNotBlank()) { "$name.$key entries must be non-blank strings" }
                value
            }
        }

        fun integer(key: String): Long = optionalInteger(key) ?: throw IllegalArgumentException("Missing $name.$key")
        fun optionalInteger(key: String): Long? {
            if (!values.containsKey(key)) return null
            val value = values[key]
            return when (value) {
                is Int -> value.toLong()
                is Long -> value
                is BigInteger -> value.longValueExact()
                else -> throw IllegalArgumentException("$name.$key must be an integer")
            }
        }

        fun map(key: String): Fields = objectMap(values[key], "$name.$key")
        fun optionalMap(key: String): Fields? = if (values.containsKey(key)) map(key) else null

        fun parameter(): String {
            only("parameter")
            return string("parameter")
        }
    }

    private inline fun <reified T : Enum<T>> enum(value: String, field: String): T {
        val key = value.uppercase(Locale.ROOT).replace('-', '_')
        return enumValues<T>().firstOrNull { it.name == key }
            ?: throw IllegalArgumentException("Unsupported $field: $value")
    }

    private fun <T> frozenList(list: List<T>): List<T> = Collections.unmodifiableList(list.toList())
    private fun <K, V> frozenMap(map: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(map))
}
