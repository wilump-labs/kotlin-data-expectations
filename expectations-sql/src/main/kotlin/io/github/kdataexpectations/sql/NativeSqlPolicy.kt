package io.github.kdataexpectations.sql

import io.github.kdataexpectations.core.ValidationException

/**
 * Restricts trusted native SQL to a conservative, single SELECT subset. Database privileges
 * and the adapter's read-only enforcement remain mandatory. Comments, session variables,
 * backslash quoting and unrecognized calls are intentionally outside this subset.
 */
object NativeSqlPolicy {
    private val forbidden = setOf(
        "INSERT", "UPDATE", "DELETE", "MERGE", "REPLACE", "CREATE", "ALTER", "DROP", "TRUNCATE",
        "GRANT", "REVOKE", "CALL", "EXEC", "EXECUTE", "PREPARE", "DEALLOCATE", "SET",
        "BEGIN", "START", "COMMIT", "ROLLBACK", "SAVEPOINT", "LOCK", "UNLOCK", "INTO",
        "LOAD", "IMPORT", "EXPORT", "OUTFILE", "DUMPFILE", "USE", "SHUTDOWN", "SCRIPT",
        "BACKUP", "ANALYZE", "OPTIMIZE", "KILL", "HANDLER", "DO", "ATTACH", "DETACH",
        "NEXTVAL", "NEXT", "VALUE", "SEQUENCE", "FOR"
    )
    private val functions = setOf(
        "COUNT", "SUM", "AVG", "MIN", "MAX", "ABS", "ROUND", "FLOOR", "CEIL", "CEILING",
        "COALESCE", "NULLIF", "IFNULL", "IF", "CAST", "CONVERT", "CONCAT", "CONCAT_WS",
        "LOWER", "UPPER", "TRIM", "LTRIM", "RTRIM", "LENGTH", "CHAR_LENGTH", "OCTET_LENGTH",
        "SUBSTRING", "SUBSTR", "LEFT", "RIGHT", "REPLACE", "LPAD", "RPAD", "MOD", "POWER",
        "GREATEST", "LEAST", "EXTRACT", "DATE", "YEAR", "MONTH", "DAY", "HOUR", "MINUTE",
        "TIMESTAMP", "DATE_ADD", "DATE_SUB", "TIMESTAMPADD", "TIMESTAMPDIFF", "DATEDIFF",
        "ROW_NUMBER", "RANK", "DENSE_RANK", "LAG", "LEAD", "FIRST_VALUE", "LAST_VALUE",
        "STDDEV", "STDDEV_POP", "STDDEV_SAMP", "VAR_POP", "VAR_SAMP", "SIGN",
        "DECIMAL", "NUMERIC", "CHAR", "VARCHAR", "DATETIME", "TIME", "DOUBLE", "FLOAT",
        "AS", "IN", "EXISTS", "OVER", "PARTITION", "VALUES", "SELECT", "FROM", "JOIN",
        "WHERE", "ON", "AND", "OR", "NOT", "WHEN", "THEN", "ELSE", "GROUP", "ORDER", "HAVING"
    )

    fun validate(sql: String) {
        if (sql.length > 100_000 || sql.isBlank()) reject("SQL must be present and bounded")
        val tokens = scan(sql)
        if (tokens.firstOrNull()?.word !in setOf("SELECT", "WITH")) reject("Only SELECT or SELECT CTE is supported")
        if (tokens.none { it.word == "SELECT" }) reject("SELECT is required")

        var depth = 0
        tokens.forEachIndexed { index, token ->
            if (token.word in forbidden) reject("Unsupported SQL keyword")
            when (token.symbol) {
                "(" -> depth++
                ")" -> {
                    depth--
                    if (depth < 0) reject("Unbalanced SQL parentheses")
                }
            }
            if (tokens.getOrNull(index + 1)?.symbol == "(" && (token.word != null || token.quoted)) {
                if (token.quoted || token.word !in functions || tokens.getOrNull(index - 1)?.symbol == ".") {
                    reject("Unsupported SQL function or construct")
                }
            }
        }
        if (depth != 0) reject("Unbalanced SQL parentheses")
    }

    fun parameterCount(sql: String): Int {
        validate(sql)
        return scan(sql).count { it.symbol == "?" }
    }

    private data class Token(val word: String? = null, val symbol: String? = null, val quoted: Boolean = false)

    private fun scan(sql: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var index = 0
        while (index < sql.length) {
            val c = sql[index]
            when {
                c.isWhitespace() -> index++
                c == '\'' || c == '"' || c == '`' -> {
                    val delimiter = c
                    var closed = false
                    index++
                    while (index < sql.length) {
                        if (sql[index] == '\\' || sql[index].isISOControl()) reject("Unsupported SQL quote escape")
                        if (sql[index] == delimiter) {
                            if (index + 1 < sql.length && sql[index + 1] == delimiter) {
                                index += 2
                                continue
                            }
                            index++
                            closed = true
                            break
                        }
                        index++
                    }
                    if (!closed) reject("Unclosed SQL quote")
                    tokens.add(Token(quoted = delimiter != '\''))
                }
                c == ';' || c == '@' || c == '#' || c == '$' || c == '\\' || c.isISOControl() ||
                    sql.startsWith("--", index) || sql.startsWith("/*", index) ||
                    sql.startsWith(":=", index) -> reject("Unsupported SQL syntax")
                c.isLetter() || c == '_' -> {
                    val start = index
                    index++
                    while (index < sql.length && (sql[index].isLetterOrDigit() || sql[index] == '_')) index++
                    tokens.add(Token(word = sql.substring(start, index).uppercase(java.util.Locale.ROOT)))
                }
                else -> {
                    tokens.add(Token(symbol = c.toString()))
                    index++
                }
            }
        }
        return tokens
    }

    private fun reject(message: String): Nothing = throw ValidationException("UNSAFE_SQL", message)
}
