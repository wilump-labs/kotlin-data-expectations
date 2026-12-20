package io.github.kdataexpectations.yaml

import io.github.kdataexpectations.core.ConfigLoad
import io.github.kdataexpectations.core.ConfigSnapshot
import io.github.kdataexpectations.core.ConfigSource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Locks the read, validate and publish sequence. Every invocation pins one immutable snapshot. */
class YamlFileConfigSource(private val path: Path) : ConfigSource {
    private var active: ConfigSnapshot? = null

    @Synchronized
    override fun load(validate: (ConfigSnapshot) -> Unit): ConfigLoad {
        return try {
            val content = Files.newInputStream(path).use { it.readNBytes(YamlConfigParser.MAX_CONFIG_BYTES + 1) }
            require(content.size <= YamlConfigParser.MAX_CONFIG_BYTES) { "YAML exceeds configuration size limit" }
            val hash = YamlConfigParser.digest(content)
            if (hash == active?.hash) return ConfigLoad(active)
            val candidate = YamlConfigParser.parse(content)
            validate(candidate)
            active = candidate
            ConfigLoad(candidate)
        } catch (error: IOException) {
            ConfigLoad(active, "Cannot read YAML configuration: ${error.javaClass.simpleName}")
        } catch (error: RuntimeException) {
            if (error is java.util.concurrent.CancellationException) throw error
            ConfigLoad(active, (error.message ?: "Configuration validation failed").take(500))
        }
    }
}
