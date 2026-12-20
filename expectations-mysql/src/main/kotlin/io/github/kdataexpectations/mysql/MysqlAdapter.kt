package io.github.kdataexpectations.mysql

import io.github.kdataexpectations.core.AdapterDescriptor
import io.github.kdataexpectations.core.ConsistencyMode
import io.github.kdataexpectations.core.ExecutionRequest
import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.ValidationException
import io.github.kdataexpectations.jdbc.JdbcAdapter
import io.github.kdataexpectations.sql.MysqlDialect
import java.sql.Connection
import javax.sql.DataSource

/**
 * MySQL 8.0/8.4 JDBC adapter. The supplied pool must use independent connections with
 * least-privilege read-only credentials and a driver configured without multi-statements.
 */
class MysqlAdapter(
    dataSource: DataSource,
    allowNativeSql: Boolean = false,
    discardConnection: ((Connection) -> Unit)? = null,
) : JdbcAdapter(
    dataSource, MysqlDialect, AdapterDescriptor("mysql", "8.0/8.4"), allowNativeSql, discardConnection,
) {
    override fun configureSession(
        connection: Connection,
        request: ExecutionRequest,
        remainingTimeout: () -> Int,
    ): () -> Unit {
        val cleanupTimeout = request.budget.statementTimeout.seconds.coerceAtLeast(1).toInt()
        val originalTimezone = connection.createStatement().use { statement ->
            statement.queryTimeout = remainingTimeout()
            statement.executeQuery("SELECT @@session.time_zone").use { result ->
                if (!result.next()) throw ValidationException("CONNECTION_ERROR", "Cannot resolve MySQL session timezone")
                result.getString(1)
            }
        }
        setTimeZone(connection, "+00:00", remainingTimeout())
        remainingTimeout()
        connection.isReadOnly = true
        remainingTimeout()
        connection.transactionIsolation = if (request.suite.consistency == ConsistencyMode.SNAPSHOT) {
            Connection.TRANSACTION_REPEATABLE_READ
        } else {
            Connection.TRANSACTION_READ_COMMITTED
        }
        connection.autoCommit = false
        connection.createStatement().use { statement ->
            statement.queryTimeout = remainingTimeout()
            // Explicit READ ONLY protects the database even when the JDBC driver has
            // disabled propagation of the read-only connection hint to the server.
            statement.execute(
                if (request.suite.consistency == ConsistencyMode.SNAPSHOT) {
                    "START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY"
                } else {
                    "START TRANSACTION READ ONLY"
                }
            )
        }
        return { setTimeZone(connection, originalTimezone, cleanupTimeout) }
    }

    override fun verifySnapshotRelation(connection: Connection, relation: RelationRef, timeout: Int) {
        val schema = relation.schema ?: connection.catalog
            ?: throw ValidationException("INVALID_IDENTIFIER", "MySQL snapshot requires an explicit or current database")
        connection.prepareStatement(
            """
            SELECT TABLE_TYPE, ENGINE FROM information_schema.TABLES
            WHERE BINARY TABLE_SCHEMA = BINARY ? AND BINARY TABLE_NAME = BINARY ?
            """.trimIndent()
        ).use { statement ->
            statement.queryTimeout = timeout
            statement.setString(1, schema)
            statement.setString(2, relation.name)
            statement.executeQuery().use { result ->
                if (!result.next() || result.getString(1) != "BASE TABLE" || !result.getString(2).equals("InnoDB", ignoreCase = true)) {
                    throw ValidationException("UNSUPPORTED_CONSISTENCY", "MySQL snapshot requires a verified InnoDB base table")
                }
                if (result.next()) {
                    throw ValidationException("UNSUPPORTED_CONSISTENCY", "Ambiguous MySQL relation metadata")
                }
            }
        }
    }

    override fun consistencyDetails(mode: ConsistencyMode): String = when (mode) {
        ConsistencyMode.SNAPSHOT -> "MySQL InnoDB REPEATABLE READ, explicit read-only transaction"
        ConsistencyMode.STATEMENT -> "MySQL READ COMMITTED, explicit read-only transaction; snapshots are statement-local"
    }

    private fun setTimeZone(connection: Connection, timezone: String, timeout: Int) {
        connection.prepareStatement("SET SESSION time_zone = ?").use { statement ->
            statement.queryTimeout = timeout
            statement.setString(1, timezone)
            statement.execute()
        }
    }
}
