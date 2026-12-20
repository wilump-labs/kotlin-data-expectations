import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.sql.BuiltInRules
import io.github.kdataexpectations.trino.TrinoAdapter
import io.github.kdataexpectations.yaml.YamlFileConfigSource
import java.io.PrintWriter
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLFeatureNotSupportedException
import java.util.logging.Logger
import javax.sql.DataSource

fun main() {
    val url = requireNotNull(System.getenv("KDE_TRINO_JDBC_URL")) { "KDE_TRINO_JDBC_URL is required" }
    val config = Files.createTempFile("expectations-trino-consumer-", ".yaml")
    try {
        Files.writeString(config, """
            schemaVersion: 1
            suites:
              - id: smoke
                dataSource: trino-host
                consistency: statement
                dataset:
                  query:
                    platform: trino
                    sql: SELECT CAST(1 AS BIGINT) AS smoke_id
                checks:
                  - id: volume
                    type: row_count_between
                    min: 1
                    max: 1
        """.trimIndent())
        val sources = DataSourceRegistry.of("trino-host" to TrinoAdapter(DriverDataSource(url), allowNativeSql = true))
        val validator = Validator(sources, RuleRegistry.of(BuiltInRules.providers()), YamlFileConfigSource(config))
        val report = validator.validate(ValidationRequest("smoke"))
        check(report.status == ValidationStatus.PASS && report.platform == "trino") { "Report: $report" }
        check(report.results.single().executionId?.matches(Regex("\\d{8}_\\d{6}_\\d{5}_[a-z0-9]+")) == true) {
            "No Trino coordinator query ID in the rule report"
        }
        println("Independent Trino ${report.platformVersion} consumer validation passed")
    } finally {
        Files.deleteIfExists(config)
    }
}

private class DriverDataSource(private val url: String) : DataSource {
    override fun getConnection(): Connection = DriverManager.getConnection(url)
    override fun getConnection(user: String, password: String): Connection = DriverManager.getConnection(url, user, password)
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(writer: PrintWriter?) { throw SQLFeatureNotSupportedException() }
    override fun setLoginTimeout(seconds: Int) { throw SQLFeatureNotSupportedException() }
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): Logger = Logger.getLogger("consumer-smoke")
    override fun isWrapperFor(type: Class<*>): Boolean = type.isInstance(this)
    override fun <T : Any> unwrap(type: Class<T>): T =
        if (isWrapperFor(type)) type.cast(this) else throw SQLFeatureNotSupportedException()
}
