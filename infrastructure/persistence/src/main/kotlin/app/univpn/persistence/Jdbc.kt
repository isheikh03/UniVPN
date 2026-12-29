package app.univpn.persistence

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Instant

/** Small helpers so every statement is prepared and every resource is closed. */
internal fun <T> Connection.query(sql: String, vararg args: Any?, row: ResultSet.() -> T): List<T> =
    prepareStatement(sql).use { statement ->
        statement.bind(args)
        statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.row()) } }
    }

internal fun Connection.run(sql: String, vararg args: Any?): Int = prepareStatement(sql).use { statement ->
    statement.bind(args)
    statement.execute()
    statement.updateCount.coerceAtLeast(0)
}

private fun PreparedStatement.bind(args: Array<out Any?>) = args.forEachIndexed { i, value ->
    when (value) {
        is Instant -> setLong(i + 1, value.toEpochMilli())
        is Boolean -> setInt(i + 1, if (value) 1 else 0)
        else -> setObject(i + 1, value)
    }
}

internal fun ResultSet.instant(column: String): Instant = Instant.ofEpochMilli(getLong(column))
internal fun ResultSet.instantOrNull(column: String): Instant? = getLong(column).let { if (wasNull()) null else Instant.ofEpochMilli(it) }
internal fun ResultSet.intOrNull(column: String): Int? = getInt(column).let { if (wasNull()) null else it }
