package io.github.kdataexpectations.h2

import io.github.kdataexpectations.core.AdapterDescriptor
import io.github.kdataexpectations.core.ConsistencyMode
import io.github.kdataexpectations.core.ExecutionRequest
import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.ValidationException
import io.github.kdataexpectations.jdbc.JdbcAdapter
import io.github.kdataexpectations.sql.H2Dialect
import java.sql.Connection
import org.h2.jdbc.JdbcConnection
import org.h2.engine.SessionLocal
import javax.sql.DataSource

/**
 * Native H2 2.x adapter. H2's JDBC read-only flag does not prevent writes, so callers
 * must supply an independent data source authenticated with SELECT-only permissions.
 */
class H2Adapter(
    dataSource: DataSource,
    allowNativeSql: Boolean = false,
    discardConnection: ((Connection) -> Unit)? = null,
) : JdbcAdapter(
    dataSource, H2Dialect, AdapterDescriptor("h2", "2.3"), allowNativeSql, discardConnection,
) {
    override fun configureSession(
        connection: Connection,
        request: ExecutionRequest,
        remainingTimeout: () -> Int,
    ): () -> Unit {
        val cleanupTimeout = request.budget.statementTimeout.seconds.coerceAtLeast(1).toInt()
        val (originalTimezone, originalTimeoutMillis) = connection.createStatement().use { statement ->
            // H2's Statement.setQueryTimeout changes the connection-wide setting.
            remainingTimeout()
            statement.executeQuery(
                "SELECT SETTING_NAME, SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS " +
                    "WHERE SETTING_NAME IN ('TIME ZONE', 'QUERY_TIMEOUT')"
            ).use { result ->
                val settings = buildMap {
                    while (result.next()) put(result.getString(1), result.getString(2))
                }
                val timezone = settings["TIME ZONE"]
                val timeout = settings["QUERY_TIMEOUT"]?.toIntOrNull()
                if (timezone == null || timeout == null || timeout < 0) {
                    throw ValidationException("CONNECTION_ERROR", "Cannot resolve H2 session settings")
                }
                timezone to timeout
            }
        }
        setTimeZone(connection, "UTC", remainingTimeout())
        remainingTimeout()
        connection.isReadOnly = true
        if (request.suite.consistency == ConsistencyMode.SNAPSHOT) {
            // H2 Snapshot isolation is stronger than REPEATABLE READ (which can admit
            // phantoms) and uses H2's extension to the standard JDBC isolation levels.
            connection.createStatement().use { statement ->
                statement.queryTimeout = remainingTimeout()
                statement.execute("SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL SNAPSHOT")
            }
            if (connection.transactionIsolation != H2_SNAPSHOT_ISOLATION) {
                throw ValidationException("UNSUPPORTED_CONSISTENCY", "H2 snapshot isolation could not be established")
            }
        } else {
            connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
        }
        remainingTimeout()
        connection.autoCommit = false
        return {
            setTimeZone(connection, originalTimezone, cleanupTimeout)
            restoreQueryTimeout(connection, originalTimeoutMillis)
        }
    }

    override fun verifySnapshotRelation(connection: Connection, relation: RelationRef, timeout: Int) {
        val schema = relation.schema ?: connection.schema
            ?: throw ValidationException("INVALID_IDENTIFIER", "H2 snapshot requires an explicit or current schema")
        connection.prepareStatement(
            "SELECT TABLE_TYPE, STORAGE_TYPE FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?"
        ).use { statement ->
            statement.queryTimeout = timeout
            statement.setString(1, schema)
            statement.setString(2, relation.name)
            statement.executeQuery().use { result ->
                if (!result.next() || result.getString(1) != "BASE TABLE" || result.getString(2) !in setOf("MEMORY", "CACHED")) {
                    throw ValidationException("UNSUPPORTED_CONSISTENCY", "H2 snapshot requires a verified local MEMORY or CACHED base table")
                }
                if (result.next()) {
                    throw ValidationException("UNSUPPORTED_CONSISTENCY", "Ambiguous H2 relation metadata")
                }
            }
        }
    }

    override fun snapshotGuard(connection: Connection, relation: RelationRef): () -> Unit {
        val session = try {
            connection.unwrap(JdbcConnection::class.java).session as? SessionLocal
        } catch (exception: Exception) {
            throw ValidationException("UNSUPPORTED_CONSISTENCY", "H2 snapshot requires an embedded native connection", exception)
        } ?: throw ValidationException("UNSUPPORTED_CONSISTENCY", "H2 snapshot requires an embedded native connection")
        val schemaName = relation.schema ?: connection.schema
        fun currentTable() = session.database.findSchema(schemaName)?.findTableOrView(session, relation.name)
        val table = currentTable()
            ?: throw ValidationException("UNSUPPORTED_CONSISTENCY", "H2 snapshot table does not exist")
        // H2 preserves row versions, but DROP/CREATE can replace a table with identical
        // schema during an open transaction. Its embedded table identity and metadata
        // modification id distinguish schema changes from normal concurrent inserts.
        val generation = table.modificationId
        return {
            val current = currentTable()
            if (current !== table || !table.isValid || table.modificationId != generation) {
                throw ValidationException("SCHEMA_CHANGED", "H2 table metadata changed during snapshot validation")
            }
        }
    }

    override fun consistencyDetails(mode: ConsistencyMode): String = when (mode) {
        ConsistencyMode.SNAPSHOT -> "H2 embedded SNAPSHOT isolation, independent transaction and metadata generation guard"
        ConsistencyMode.STATEMENT -> "H2 READ COMMITTED, snapshots are statement-local"
    }

    private fun setTimeZone(connection: Connection, timezone: String, timeout: Int) {
        connection.prepareStatement("SET TIME ZONE ?").use { statement ->
            statement.queryTimeout = timeout
            statement.setString(1, timezone)
            statement.execute()
        }
    }

    private fun restoreQueryTimeout(connection: Connection, millis: Int) {
        val seconds = ((millis.toLong() + 999) / 1000).coerceAtMost(Int.MAX_VALUE / 1000L).toInt()
        connection.prepareStatement("SET QUERY_TIMEOUT ?").use { statement ->
            // Refresh the driver's cached JDBC timeout, then restore the exact native value.
            statement.queryTimeout = seconds
            if (millis != seconds * 1000) {
                statement.setInt(1, millis)
                statement.execute()
            }
        }
    }

    private companion object {
        const val H2_SNAPSHOT_ISOLATION = 6
    }
}
