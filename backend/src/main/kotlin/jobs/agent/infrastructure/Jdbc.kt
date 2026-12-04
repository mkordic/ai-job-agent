package jobs.agent.infrastructure

import java.sql.Connection
import java.sql.ResultSet

internal fun ResultSet.strings(column: String): List<String> =
    (getArray(column)?.array as? Array<*>)?.map { it as String } ?: emptyList()

internal inline fun <T> ResultSet.collect(map: ResultSet.() -> T): List<T> = buildList { while (next()) add(map()) }

/** Runs [block] in one transaction. The block must not return non-locally. */
internal inline fun <T> Connection.transaction(block: () -> T): T {
    autoCommit = false
    try {
        return block().also { commit() }
    } catch (e: Throwable) {
        rollback()
        throw e
    } finally {
        autoCommit = true
    }
}
