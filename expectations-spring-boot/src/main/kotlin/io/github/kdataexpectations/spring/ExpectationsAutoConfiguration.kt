package io.github.kdataexpectations.spring

import io.github.kdataexpectations.core.ConfigSource
import io.github.kdataexpectations.core.DataSourceRegistry
import io.github.kdataexpectations.core.DataPlatformAdapter
import io.github.kdataexpectations.core.RuleProvider
import io.github.kdataexpectations.core.RuleRegistry
import io.github.kdataexpectations.core.Validator
import io.github.kdataexpectations.yaml.YamlFileConfigSource
import io.github.kdataexpectations.sql.BuiltInRules
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import java.nio.file.Path

@AutoConfiguration
class ExpectationsConfigAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(ConfigSource::class)
    @ConditionalOnProperty(prefix = "data.expectations.config", name = ["path"])
    fun expectationsConfigSource(environment: Environment): ConfigSource =
        YamlFileConfigSource(Path.of(environment.getRequiredProperty("data.expectations.config.path")))

    @Bean
    @ConditionalOnMissingBean(RuleRegistry::class)
    fun expectationsRuleRegistry(providers: ObjectProvider<RuleProvider>): RuleRegistry =
        RuleRegistry.of(BuiltInRules.providers() + providers.orderedStream().toList())

    @Bean
    @ConditionalOnMissingBean(DataSourceRegistry::class)
    @ConditionalOnBean(DataPlatformAdapter::class)
    fun expectationsSourceRegistry(adapters: Map<String, DataPlatformAdapter>): DataSourceRegistry =
        DataSourceRegistry.of(*adapters.toList().toTypedArray())
}

@AutoConfiguration(after = [ExpectationsConfigAutoConfiguration::class])
class ExpectationsAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(Validator::class)
    @ConditionalOnBean(DataSourceRegistry::class, RuleRegistry::class, ConfigSource::class)
    fun expectationsValidator(
        sources: DataSourceRegistry,
        rules: RuleRegistry,
        configSource: ConfigSource,
    ): Validator = Validator(sources, rules, configSource)
}
