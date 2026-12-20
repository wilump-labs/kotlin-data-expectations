package io.github.kdataexpectations.demo

import org.springframework.core.env.Environment
import java.nio.file.Files
import java.nio.file.Path

internal class DemoRuntime(
    val platform: String,
    val scenario: String,
    val configPath: Path,
    val database: SeededDatabase,
    val verifyFixtures: Boolean,
    val strict: Boolean,
    val reportPath: Path?,
    private val temporaryDirectory: Path?,
) : AutoCloseable {
    override fun close() {
        try {
            database.close()
        } finally {
            temporaryDirectory?.let { directory ->
                Files.deleteIfExists(directory.resolve("expectations.yaml"))
                Files.deleteIfExists(directory)
            }
        }
    }

    companion object {
        private val scenarios = setOf("valid", "invalid", "insufficient-history", "reload", "invalid-config")

        fun create(environment: Environment): DemoRuntime {
            val scenario = environment.getProperty("demo.scenario", "valid")
            require(scenario in scenarios) { "Unknown demo scenario: $scenario" }
            val platform = if (environment.activeProfiles.contains("mysql")) "mysql" else "h2"
            val supplied = environment.getProperty("demo.config-path")?.let(Path::of)
                ?: environment.getProperty("data.expectations.config.path")?.let(Path::of)
            val mutating = scenario == "reload" || scenario == "invalid-config"
            // The reload examples modify a disposable copy, never the user's configuration.
            val directory = if (supplied == null || mutating) Files.createTempDirectory("data-expectations-demo-") else null
            val configPath = if (directory != null) directory.resolve("expectations.yaml") else supplied!!
            var database: SeededDatabase? = null
            try {
                if (directory != null) {
                    if (supplied != null) Files.copy(supplied, configPath)
                    else Files.writeString(configPath, resource("expectations-$platform.yaml"))
                }
                database = DemoDataSeeder.prepare(platform, scenario, environment)
                return DemoRuntime(
                    platform, scenario, configPath, database,
                    environment.getProperty("demo.verify-fixtures", Boolean::class.java, true),
                    environment.getProperty("demo.strict", Boolean::class.java, false),
                    environment.getProperty("demo.report-path")?.let(Path::of),
                    directory,
                )
            } catch (error: Throwable) {
                database?.close()
                directory?.let {
                    Files.deleteIfExists(configPath)
                    Files.deleteIfExists(it)
                }
                throw error
            }
        }
    }
}
