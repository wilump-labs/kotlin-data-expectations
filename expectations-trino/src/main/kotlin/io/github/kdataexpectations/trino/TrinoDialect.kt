package io.github.kdataexpectations.trino

import io.github.kdataexpectations.core.RelationRef
import io.github.kdataexpectations.core.ValidationException
import io.github.kdataexpectations.sql.SqlColumnKind
import io.github.kdataexpectations.sql.SqlTypedTimestampDialect

internal class TrinoDialect(private val snapshotId: Long? = null) : SqlTypedTimestampDialect {
    override val id = "trino"

    override fun quoteIdentifier(identifier: String): String {
        if (identifier.isBlank() || identifier.length > 256 || identifier.any(Char::isISOControl)) {
            throw ValidationException("INVALID_IDENTIFIER", "Identifier must be non-empty and contain no control characters")
        }
        return "\"${identifier.replace("\"", "\"\"")}\""
    }

    override fun relation(ref: RelationRef): String {
        if (ref.catalog == null || ref.schema == null) {
            throw ValidationException("INVALID_IDENTIFIER", "Trino relations require catalog.schema.table")
        }
        val relation = super.relation(ref)
        return snapshotId?.let { "$relation FOR VERSION AS OF BIGINT '$it'" } ?: relation
    }

    override fun timestampParameter(): String = "CAST(? AS TIMESTAMP(6) WITH TIME ZONE)"

    override fun timestampParameter(columnKind: SqlColumnKind?): String =
        if (columnKind == SqlColumnKind.LOCAL_DATE_TIME) {
            "CAST(at_timezone(${timestampParameter()}, 'UTC') AS TIMESTAMP(6))"
        } else timestampParameter()

    override fun exactText(expression: String) = "to_utf8($expression)"
    override fun decodeExactText(expression: String) = "from_utf8($expression)"
    override fun nullSafeEqual(left: String, right: String) = "$left IS NOT DISTINCT FROM $right"
}
