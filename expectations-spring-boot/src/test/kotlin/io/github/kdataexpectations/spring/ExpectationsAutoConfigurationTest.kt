package io.github.kdataexpectations.spring

import io.github.kdataexpectations.core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource

class ExpectationsAutoConfigurationTest {
    @Test
    fun `source only created when explicitly configured and validator requires host registries`() {
        AnnotationConfigApplicationContext().use { context ->
            context.register(ExpectationsConfigAutoConfiguration::class.java, ExpectationsAutoConfiguration::class.java)
            context.refresh()
            assertTrue(context.getBeansOfType(ConfigSource::class.java).isEmpty())
            assertTrue(context.getBeansOfType(Validator::class.java).isEmpty())
        }
        AnnotationConfigApplicationContext().use { context ->
            context.environment.propertySources.addFirst(MapPropertySource("test-config", mapOf("data.expectations.config.path" to "demo.yaml")))
            context.register(ExpectationsConfigAutoConfiguration::class.java, ExpectationsAutoConfiguration::class.java)
            context.refresh()
            assertEquals(1, context.getBeansOfType(ConfigSource::class.java).size)
            assertTrue(context.getBeansOfType(Validator::class.java).isEmpty())
        }
    }
    @Test
    fun `default registries use explicit adapter bean names and can be overridden`() {
        val adapter = object : DataPlatformAdapter {
            override val descriptor = AdapterDescriptor("test", "1")
            override fun open(request: ExecutionRequest): RunContext = error("Not needed")
        }
        AnnotationConfigApplicationContext().use { context ->
            context.beanFactory.registerSingleton("metrics", adapter)
            context.environment.propertySources.addFirst(
                MapPropertySource("test-config", mapOf("data.expectations.config.path" to "demo.yaml")))
            context.register(ExpectationsConfigAutoConfiguration::class.java, ExpectationsAutoConfiguration::class.java)
            context.refresh()
            assertSame(adapter, context.getBean(DataSourceRegistry::class.java).get("metrics"))
            assertEquals("not_null", context.getBean(RuleRegistry::class.java).get("not_null").type)
            assertEquals(1, context.getBeansOfType(Validator::class.java).size)
        }
        AnnotationConfigApplicationContext().use { context ->
            val custom = RuleRegistry.of(emptyList())
            context.beanFactory.registerSingleton("customRules", custom)
            context.register(ExpectationsConfigAutoConfiguration::class.java, ExpectationsAutoConfiguration::class.java)
            context.refresh()
            assertSame(custom, context.getBean(RuleRegistry::class.java))
        }
    }
}
