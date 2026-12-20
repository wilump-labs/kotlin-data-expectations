package io.github.kdataexpectations.yaml

import io.github.kdataexpectations.core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class YamlConfigTest {
    @TempDir lateinit var directory: Path

    private val good = """
        schemaVersion: 1
        suites:
          - id: daily
            dataSource: metrics
            dataset:
              relation:
                schema: analytics
                name: daily_metrics
            parameters:
              windowStart: {type: instant}
              windowEnd: {type: instant}
            scope:
              timestampColumn: observed_at
              from: {parameter: windowStart}
              toExclusive: {parameter: windowEnd}
              zone: UTC
            checks:
              - id: range
                type: values_between
                column: metric
                min: 1.1234567890123456789
                max: 500
    """.trimIndent()

    @Test
    fun `preserves exact decimal and typed fields`() {
        val snapshot = YamlConfigParser.parse(good.toByteArray())
        val suite = snapshot.suites.single()
        assertEquals("metrics", suite.dataSource)
        assertEquals("windowStart", suite.scope!!.fromParameter)
        assertEquals(BigDecimal("1.1234567890123456789"), suite.rules.single().options["min"])
    }

    @Test
    fun `rejects duplicate unknown and malformed structures`() {
        listOf(
            good.replace("schemaVersion: 1", "schemaVersion: 1\nschemaVersion: 1"),
            good.replace("schemaVersion: 1", "schemaVersion: 2"),
            good.replace("schemaVersion: 1", "<<: {schemaVersion: 2}\nschemaVersion: 1"),
            good.replace("schemaVersion: 1", "schemaVersion: 1\nunknown: true"),
            good.replace("schema: analytics", "schema: analytics\n        bogus: true"),
            good.replace("from: {parameter: windowStart}", "from: {parameter: absent}"),
            good.replace("type: instant", "type: unrecognized"),
            good.replace("type: values_between", "type: values_between\n        maxFailures: -1"),
        ).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { YamlConfigParser.parse(bad.toByteArray()) }
        }
    }

    @Test
    fun `rejects candidate validation failure and retains last good until recovery`() {
        val file = directory.resolve("config.yaml")
        val source = YamlFileConfigSource(file)
        Files.writeString(file, good)
        val first = source.load {}
        assertNotNull(first.snapshot)
        assertNull(first.error)
        Files.writeString(file, good.replace("metrics", "absent"))
        val stale = source.load { require(it.suites.single().dataSource == "metrics") { "Unknown source" } }
        assertEquals(first.snapshot!!.hash, stale.snapshot!!.hash)
        assertNotNull(stale.error)
        Files.writeString(file, "invalid: [")
        assertEquals(first.snapshot!!.hash, source.load {}.snapshot!!.hash)
        Files.writeString(file, good.replace("max: 500", "max: 501"))
        val recovered = source.load {}
        assertNotEquals(first.snapshot!!.hash, recovered.snapshot!!.hash)
        assertNull(recovered.error)
    }

    @Test
    fun `sampling requires explicit bounded projection`() {
        val sampled = good.replace("max: 500", "max: 500\n        sampleLimit: 3\n        sampleColumns: [metric]")
        val rule = YamlConfigParser.parse(sampled.toByteArray()).suites.single().rules.single()
        assertEquals(3, rule.sampleLimit)
        assertEquals(listOf("metric"), rule.sampleColumns)
        assertFalse(rule.options.containsKey("sampleLimit"))
        for (bad in listOf(
            sampled.replace("sampleLimit: 3", "sampleLimit: 21"),
            sampled.replace("sampleColumns: [metric]", "sampleColumns: []"),
            sampled.replace("sampleColumns: [metric]", "sampleColumns: ['*']"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { YamlConfigParser.parse(bad.toByteArray()) }
        }
    }

    @Test
    fun `serializes candidate publication through concurrent reloads`() {
        val file = directory.resolve("reload.yaml")
        val source = YamlFileConfigSource(file)
        Files.writeString(file, good)
        val firstEntered = CountDownLatch(1)
        val publishFirst = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<io.github.kdataexpectations.core.ConfigLoad> {
                source.load { firstEntered.countDown(); check(publishFirst.await(5, TimeUnit.SECONDS)) }
            }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            val newer = good.replace("max: 500", "max: 501")
            Files.writeString(file, newer)
            val second = executor.submit<io.github.kdataexpectations.core.ConfigLoad> { source.load {} }
            publishFirst.countDown()
            assertEquals(YamlConfigParser.digest(good.toByteArray()), first.get(5, TimeUnit.SECONDS).snapshot!!.hash)
            val latestHash = YamlConfigParser.digest(newer.toByteArray())
            assertEquals(latestHash, second.get(5, TimeUnit.SECONDS).snapshot!!.hash)
            Files.writeString(file, "bad: [")
            assertEquals(latestHash, source.load {}.snapshot!!.hash)
        } finally {
            publishFirst.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `startup invalid returns missing snapshot and error`() {
        val source = YamlFileConfigSource(directory.resolve("config.yaml"))
        val load = source.load {}
        assertNull(load.snapshot)
        assertNotNull(load.error)
    }

    @Test
    fun `active validator run pins original rules while newer YAML is published`() {
        val file = directory.resolve("active-run.yaml")
        val oldText = """
            schemaVersion: 1
            suites:
              - id: suite
                dataSource: local
                dataset:
                  relation: {name: observations}
                checks:
                  - id: first
                    type: fake
                    max: 1
                  - id: second
                    type: fake
                    max: 1
        """.trimIndent()
        Files.writeString(file, oldText)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val provider = object : RuleProvider {
            override val type = "fake"
            override fun validate(rule: RuleSpec) = Unit
            override fun evaluate(rule: RuleSpec, result: QueryResult): RuleOutcome {
                val maximum = (rule.options["max"] as Number).toInt()
                if (rule.id == "first" && maximum == 1) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return RuleOutcome(observed = mapOf("max" to maximum))
            }
        }
        val adapter = object : DataPlatformAdapter {
            override val descriptor = AdapterDescriptor("fake", "1")
            override fun open(request: ExecutionRequest) = object : RunContext {
                override val consistency = ConsistencyEvidence(request.suite.consistency, "fixture")
                override fun compile(operation: PlanOperation) = CompiledPlan("fake")
                override fun start(query: CompiledPlan, budget: RemainingBudget) = object : ExecutionHandle {
                    override val executionId = "fixture"
                    override fun awaitOutcome(budget: RemainingBudget) = QueryResult(emptyList(), emptyList())
                    override fun requestCancel() = true
                    override fun terminalStatus() = TerminalStatus.SUCCEEDED
                    override fun close() = Unit
                }
                override fun close() = Unit
            }
        }
        val validator = Validator(DataSourceRegistry.of("local" to adapter), RuleRegistry.of(listOf(provider)),
            YamlFileConfigSource(file))
        try {
            val first = executor.submit<ValidationReport> { validator.validate(ValidationRequest("suite")) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val nextVersion = directory.resolve("active-run.next.yaml")
            Files.writeString(nextVersion, oldText.replace("max: 1", "max: 2"))
            Files.move(nextVersion, file, ATOMIC_MOVE, REPLACE_EXISTING)
            val second = executor.submit<ValidationReport> { validator.validate(ValidationRequest("suite")) }
                .get(5, TimeUnit.SECONDS)
            release.countDown()
            val original = first.get(5, TimeUnit.SECONDS)
            assertNotEquals(original.configHash, second.configHash)
            assertEquals(listOf(1, 1), original.results.map { it.observed["max"] })
            assertEquals(listOf(2, 2), second.results.map { it.observed["max"] })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
