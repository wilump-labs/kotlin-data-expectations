import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.h2.H2Adapter
import io.github.kdataexpectations.sql.BuiltInRules
import io.github.kdataexpectations.yaml.YamlFileConfigSource
import org.h2.jdbcx.JdbcDataSource
import java.nio.file.Files

fun main() {
    val dataSource = JdbcDataSource().apply {
        setURL("jdbc:h2:mem:consumer;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
        user = "sa"
    }
    val config = Files.createTempFile("expectations-consumer-", ".yaml")
    try {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE observations (metric_value INTEGER)")
                statement.execute("INSERT INTO observations VALUES (1), (2), (3)")
            }
        }
        Files.writeString(config, """
            schemaVersion: 1
            suites:
              - id: smoke
                dataSource: local
                consistency: statement
                dataset:
                  relation:
                    schema: public
                    name: observations
                checks:
                  - id: volume
                    type: row_count_between
                    min: 3
                    max: 3
        """.trimIndent())
        val validator = Validator(
            DataSourceRegistry.of("local" to H2Adapter(dataSource)),
            RuleRegistry.of(BuiltInRules.providers()),
            YamlFileConfigSource(config),
        )
        val report = validator.validate(ValidationRequest("smoke"))
        check(report.status == ValidationStatus.PASS) { "Report: $report" }
        println("Independent consumer validation passed")
    } finally {
        Files.deleteIfExists(config)
        dataSource.connection.use { it.createStatement().use { st -> st.execute("SHUTDOWN") } }
    }
}
