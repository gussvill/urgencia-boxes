package dev.urgencia.app

import java.util.Optional
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.jdbc.core.simple.JdbcClient

/** The lookup of the session of a run sends the run as a bound parameter, never inside the text of the statement. */
class JdbcRunSessionsTest {
    private val client = Mockito.mock(JdbcClient::class.java, Mockito.RETURNS_DEEP_STUBS)

    private fun statements(): List<String> = Mockito.mockingDetails(client).invocations
        .filter { it.method.name == "sql" }.map { it.arguments[0] as String }

    @Test
    fun scn004_theSessionOfARunIsTheOneTheDatabaseGives() {
        Mockito.`when`(client.sql(Mockito.anyString()).param("run-a").query(String::class.java).optional()).thenReturn(Optional.of("digest-a"))

        assertEquals("digest-a", JdbcRunSessions(client).sessionOf("run-a"))
    }

    @Test
    fun scn004_aRunThatTheDatabaseDoesNotKnowHasNoSession() {
        Mockito.`when`(client.sql(Mockito.anyString()).param("run-zz").query(String::class.java).optional()).thenReturn(Optional.empty())

        assertNull(JdbcRunSessions(client).sessionOf("run-zz"))
    }

    @Test
    fun scn004_theRunTravelsAsAParameterOfTheStatement() {
        Mockito.`when`(client.sql(Mockito.anyString()).param("run-a").query(String::class.java).optional()).thenReturn(Optional.empty())

        JdbcRunSessions(client).sessionOf("run-a")

        val sent = statements().last()
        assertFalse(sent.contains("run-a"))
        assertEquals(1, sent.count { it == '?' })
    }
}
