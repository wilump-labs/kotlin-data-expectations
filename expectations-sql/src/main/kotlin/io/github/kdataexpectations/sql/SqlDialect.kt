package io.github.kdataexpectations.sql

import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.ValidationException

/**
 * SQL syntax differences are isolated from the logical compiler and rule evaluation.
 * Implementations must handle an identifier as a single component of a qualified name.
 */
interface SqlDialect {
    val id: String
    fun quoteIdentifier(identifier: String): String
    fun timestampParameter(): String
    fun exactText(expression: String): String
    fun decodeExactText(expression: String): String
    fun nullSafeEqual(left: String, right: String): String

    fun relation(ref: RelationRef): String =
        listOfNotNull(ref.catalog, ref.schema, ref.name).joinToString(".") { quoteIdentifier(it) }
}

/** Optional rendering for instant parameters whose SQL type depends on the temporal column. */
interface SqlTypedTimestampDialect : SqlDialect {
    fun timestampParameter(columnKind: SqlColumnKind?): String
}

object MysqlDialect : SqlDialect {
    override val id = "mysql"
    override fun quoteIdentifier(identifier: String) = quote(identifier, '`')
    override fun timestampParameter() = "CAST(? AS DATETIME(6))"
    override fun exactText(expression: String) = "CAST(CONVERT($expression USING utf8mb4) AS BINARY)"
    override fun decodeExactText(expression: String) = "CONVERT($expression USING utf8mb4)"
    override fun nullSafeEqual(left: String, right: String) = "$left <=> $right"
}

object H2Dialect : SqlDialect {
    override val id = "h2"
    override fun quoteIdentifier(identifier: String) = quote(identifier, '"')
    override fun timestampParameter() = "CAST(? AS TIMESTAMP(6))"
    override fun exactText(expression: String) = "STRINGTOUTF8($expression)"
    override fun decodeExactText(expression: String) = "UTF8TOSTRING($expression)"
    override fun nullSafeEqual(left: String, right: String) = "$left IS NOT DISTINCT FROM $right"
}

/** Local date-times are interpreted as UTC for scope/temporal rules by JDBC adapters. */
enum class SqlColumnKind { TEXT, EXACT_NUMBER, APPROX_NUMBER, DATE, TIMESTAMP, LOCAL_DATE_TIME, BOOLEAN, OTHER }

private fun quote(identifier: String, delimiter: Char): String {
    if (identifier.isBlank() || identifier.length > 256 || identifier.any(Char::isISOControl)) {
        throw ValidationException("INVALID_IDENTIFIER", "Identifier must be non-empty and contain no control characters")
    }
    val token = delimiter.toString()
    return token + identifier.replace(token, token + token) + token
}
