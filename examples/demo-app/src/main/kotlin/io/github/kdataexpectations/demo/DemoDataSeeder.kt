package io.github.kdataexpectations.demo

import org.springframework.core.env.Environment
import java.io.PrintWriter
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.Calendar
import java.util.TimeZone
import java.util.UUID
import java.util.logging.Logger
import javax.sql.DataSource

internal object DemoDataSeeder {
    private val allowedTables = setOf("observations", "quality_issues", "coverage", "zero_history")
    private const val MYSQL_URL = "jdbc:mysql://127.0.0.1:33306/expectations_demo?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false"
    private const val DEMO_MARKER = "kdata-expectations-local-demo-2026-v1"

    fun prepare(platform: String, scenario: String, environment: Environment): SeededDatabase {
        val configuredUrl = environment.getProperty("spring.datasource.url")
        if (platform == "mysql") {
            verifyMysqlEndpoint(environment.getProperty("demo.jdbc-url"))
            verifyMysqlEndpoint(configuredUrl)
            val writer = LocalDataSource(MYSQL_URL, "demo_seed", "local-demo-seed")
            writer.connection.use { connection ->
                // No DDL or DML before verifying the disposable compose database.
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT marker FROM expectations_demo.demo_marker").use { rows ->
                        check(rows.next() && rows.getString(1) == DEMO_MARKER && !rows.next()) {
                            "Refusing to seed database without the disposable demo marker"
                        }
                    }
                }
                seed(connection, "mysql", "expectations_demo", scenario)
            }
            return SeededDatabase(LocalDataSource(MYSQL_URL, "demo_reader", "local-demo-reader"))
        }
        require(platform == "h2") { "Unknown demo platform: $platform" }
        require(configuredUrl == null && environment.getProperty("demo.jdbc-url") == null) {
            "External database URL overrides are not permitted for the H2 demo"
        }
        val url = "jdbc:h2:mem:demo_${UUID.randomUUID()};DATABASE_TO_LOWER=TRUE"
        val bootstrap = LocalDataSource(url, "sa", "local-demo-seed").connection
        try {
            seed(bootstrap, "h2", "analytics", scenario)
            // Retain the bootstrap connection for the in-memory database lifetime.
            return SeededDatabase(LocalDataSource(url, "demo_reader", "demo-reader"), bootstrap)
        } catch (error: Throwable) {
            bootstrap.close()
            throw error
        }
    }

    internal fun verifyMysqlEndpoint(override: String?) {
        require(override == null || override == MYSQL_URL) {
            "Refusing to seed any MySQL endpoint other than the disposable loopback demo"
        }
    }

    private fun seed(connection: Connection, platform: String, schema: String, scenario: String) {
        val fixture = when (scenario) {
            "reload" -> "invalid"
            "invalid-config" -> "valid"
            else -> scenario
        }
        val rows = resource("observations.csv").lineSequence().drop(1).filter { it.isNotBlank() }
            .map { line -> line.split(',') }
            .filter { it[0] == fixture }
            .toList()
        require(rows.isNotEmpty()) { "Unknown seed scenario: $scenario" }

        connection.createStatement().use { statement ->
            if (platform == "h2") statement.execute("SET TIME ZONE 'UTC'")
            resource("db/$platform/schema.sql").split(';').filter { it.isNotBlank() }.forEach(statement::execute)
        }
        connection.autoCommit = false
        try {
            connection.createStatement().use { statement ->
                allowedTables.forEach { table -> statement.executeUpdate("DELETE FROM $schema.$table") }
            }
            for ((table, values) in rows.groupBy { it[1] }) {
                check(table in allowedTables)
                connection.prepareStatement(
                    "INSERT INTO $schema.$table (series_id, observed_at, metric_value, metric_low, metric_high) VALUES (?, ?, ?, ?, ?)"
                ).use { insert ->
                    values.forEach { row ->
                        check(row.size == 7)
                        insert.setString(1, row[2])
                        insert.setTimestamp(2, Timestamp.from(Instant.parse(row[3])), utcCalendar())
                        for (index in 4..6) {
                            if (row[index].isEmpty()) insert.setNull(index - 1, Types.DECIMAL)
                            else insert.setBigDecimal(index - 1, BigDecimal(row[index]))
                        }
                        insert.addBatch()
                    }
                    insert.executeBatch()
                }
            }
            connection.commit()
        } catch (error: Throwable) {
            connection.rollback()
            throw error
        } finally {
            connection.autoCommit = true
        }
    }

    private fun utcCalendar(): Calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
}

internal fun resource(path: String): String = requireNotNull(DemoDataSeeder::class.java.classLoader.getResourceAsStream(path)) {
    "Missing demo resource: $path"
}.bufferedReader(Charsets.UTF_8).use { it.readText() }

internal class SeededDatabase(val reader: DataSource, private val bootstrap: Connection? = null) : AutoCloseable {
    override fun close() {
        bootstrap?.close()
    }
}

/** A simple, isolated demo datasource. The production application provides its own datasource. */
internal class LocalDataSource(private val url: String, private val username: String, private val password: String) : DataSource {
    override fun getConnection(): Connection = DriverManager.getConnection(url, username, password)
    override fun getConnection(username: String, password: String): Connection = DriverManager.getConnection(url, username, password)
    override fun getLogWriter(): PrintWriter? = DriverManager.getLogWriter()
    override fun setLogWriter(out: PrintWriter?) = throw UnsupportedOperationException("Global JDBC log writer")
    override fun getLoginTimeout(): Int = DriverManager.getLoginTimeout()
    override fun setLoginTimeout(seconds: Int) = throw UnsupportedOperationException("Global JDBC login timeout")
    override fun getParentLogger(): Logger = Logger.getLogger(LocalDataSource::class.java.name)
    override fun <T : Any?> unwrap(iface: Class<T>): T {
        if (!isWrapperFor(iface)) throw java.sql.SQLException("Not a wrapper for ${iface.name}")
        return iface.cast(this)
    }
    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this)
}
