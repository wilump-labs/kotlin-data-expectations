package io.github.kdataexpectations.demo

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class DemoSmokeTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `all scenarios produce deterministic report through public validator`() {
        for (scenario in listOf("valid", "invalid", "insufficient-history", "reload", "invalid-config")) {
            val report = directory.resolve("$scenario.json")
            assertEquals(0, runDemo("--demo.scenario=$scenario", "--demo.report-path=$report"), scenario)
            val json = ObjectMapper().readTree(Files.readString(report))
            assertEquals(scenario, json["scenario"].asText())
            assertFalse(json["reports"].isEmpty)
            assertEquals("h2", json["reports"][0]["platform"].asText())
        }
    }

    @Test
    fun `strict mode gates unexpected data and validates external path`() {
        val external = directory.resolve("rules.yaml")
        Files.writeString(external, resource("expectations-h2.yaml"))
        assertEquals(0, runDemo("--demo.scenario=valid", "--demo.config-path=$external", "--demo.strict=true"))
        assertEquals(2, runDemo("--demo.scenario=invalid", "--demo.config-path=$external", "--demo.strict=true"))
        assertEquals(resource("expectations-h2.yaml"), Files.readString(external))
    }

    @Test
    fun `disposable database gate rejects external or overridden mysql endpoints`() {
        assertThrows(IllegalArgumentException::class.java) {
            DemoDataSeeder.verifyMysqlEndpoint("jdbc:mysql://production:3306/expectations_demo")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DemoDataSeeder.verifyMysqlEndpoint("jdbc:mysql://127.0.0.1:33306/other")
        }
    }
}
