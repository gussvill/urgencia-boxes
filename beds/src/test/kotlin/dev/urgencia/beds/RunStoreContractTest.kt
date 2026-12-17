package dev.urgencia.beds

import java.lang.reflect.Proxy
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcOperations

/**
 * URG-004 durable state of a turn (SCN-021: the idempotency of a key lasts for the whole life of the turn, restarts
 * included). The database is not available to the unit suite: the SQL is checked through a recording double and
 * the real statements run in the Compose startup suite.
 */
class RunStoreContractTest {
    private class Call(val name: String, val arguments: List<Any?>)

    private fun recording(rows: List<String>): Pair<JdbcOperations, MutableList<Call>> {
        val calls = mutableListOf<Call>()
        val jdbc = Proxy.newProxyInstance(
            JdbcOperations::class.java.classLoader, arrayOf(JdbcOperations::class.java),
        ) { _, method, arguments ->
            // A varargs call reaches the proxy as one array: flatten it back into the arguments of the call.
            val flat = arguments.orEmpty().flatMap { if (it is Array<*>) it.toList() else listOf(it) }
            calls.add(Call(method.name, flat))
            when (method.name) {
                "queryForList" -> rows
                "update" -> 1
                else -> null
            }
        } as JdbcOperations
        return jdbc to calls
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_the_memory_store_keeps_each_turn_apart() {
        val store = MemoryRunStore()
        assertNull(store.load("run-a"))
        store.save("run-a", "first")
        store.save("run-b", "other")
        store.save("run-a", "second")
        assertEquals("second", store.load("run-a"))
        assertEquals("other", store.load("run-b"))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_the_database_store_reads_one_row_per_turn() {
        val (jdbc, calls) = recording(listOf("stored text"))
        assertEquals("stored text", JdbcRunStore(jdbc).load("run-a"))
        val call = calls.single()
        assertEquals("queryForList", call.name)
        assertTrue((call.arguments[0] as String).contains("beds.run_state") && (call.arguments[0] as String).contains("run_id = ?"))
        assertEquals(String::class.java, call.arguments[1])
        assertEquals("run-a", call.arguments[2])
        assertNull(JdbcRunStore(recording(emptyList()).first).load("run-b"))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_the_database_store_replaces_the_state_of_one_turn_in_a_single_statement() {
        val (jdbc, calls) = recording(emptyList())
        JdbcRunStore(jdbc).save("run-a", "stored text")
        val call = calls.single()
        assertEquals("update", call.name)
        val sql = call.arguments[0] as String
        assertTrue(sql.contains("INSERT INTO beds.run_state") && sql.contains("ON CONFLICT (run_id) DO UPDATE"), sql)
        assertEquals(listOf<Any?>("run-a", "stored text"), call.arguments.drop(1))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_only_a_shared_deployment_with_a_database_keeps_the_state_durable() {
        val dataSource = Proxy.newProxyInstance(
            DataSource::class.java.classLoader, arrayOf(DataSource::class.java),
        ) { _, _, _ -> null } as DataSource
        assertTrue(selectRunStore("", dataSource) is JdbcRunStore)
        assertTrue(selectRunStore("ephemeral", dataSource) is MemoryRunStore)
        assertTrue(selectRunStore("", null) is MemoryRunStore)
        assertTrue(selectRunStore("ephemeral", null) is MemoryRunStore)
    }
}
