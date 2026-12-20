package io.github.kdataexpectations.demo

import io.github.kdataexpectations.core.ConfigSource
import io.github.kdataexpectations.core.DataSourceRegistry
import io.github.kdataexpectations.core.RuleRegistry
import io.github.kdataexpectations.h2.H2Adapter
import io.github.kdataexpectations.mysql.MysqlAdapter
import io.github.kdataexpectations.sql.BuiltInRules
import io.github.kdataexpectations.yaml.YamlFileConfigSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import kotlin.system.exitProcess

@SpringBootApplication(proxyBeanMethods = false)
class DemoApplication {
    @Bean(destroyMethod = "close")
    internal fun demoRuntime(environment: Environment): DemoRuntime = DemoRuntime.create(environment)

    @Bean
    internal fun demoSources(runtime: DemoRuntime): DataSourceRegistry {
        val adapter = if (runtime.platform == "mysql") MysqlAdapter(runtime.database.reader, allowNativeSql = true)
        else H2Adapter(runtime.database.reader, allowNativeSql = true)
        return DataSourceRegistry.of("metrics" to adapter)
    }

    @Bean
    fun demoRules(): RuleRegistry = RuleRegistry.of(BuiltInRules.providers())

    @Bean
    internal fun demoConfig(runtime: DemoRuntime): ConfigSource = YamlFileConfigSource(runtime.configPath)
}

fun main(args: Array<String>) {
    exitProcess(runDemo(*args))
}

/** The packaged entry point and smoke test both execute the same Spring Boot application. */
fun runDemo(vararg args: String): Int = try {
    SpringApplicationBuilder(DemoApplication::class.java)
        .web(WebApplicationType.NONE)
        .run(*args)
        .use { context -> context.getBean(DemoRunner::class.java).run() }
} catch (error: Exception) {
    System.err.println("Demo could not execute: ${error.message ?: error.javaClass.simpleName}")
    1
}
