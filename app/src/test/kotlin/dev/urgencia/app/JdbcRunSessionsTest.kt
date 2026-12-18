package dev.urgencia.app

import java.time.Instant
import java.util.Optional
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * The lookup of the session of a run sends the run as a bound parameter, never inside the text of the statement, and
 * hands back the session as the store of sessions locks it.
 */
class JdbcRunSessionsTest {
    private val client = Mockito.mock(JdbcClient::class.java, Mockito.RETURNS_DEEP_STUBS)
    private val sessions = Mockito.mock(SessionStore::class.java)
    private val opened = Instant.parse("2026-12-17T12:00:00Z")
    private val stored = StoredSession("digest-a", opened, opened.plusSeconds(30), Budget(opened, 0))

    private fun statements(): List<String> = Mockito.mockingDetails(client).invocations
        .filter { it.method.name == "sql" }.map { it.arguments[0] as String }

    @Test
    fun scn004_theSessionOfARunIsTheOneTheStoreLocksForTheDigestTheDatabaseGives() {
        Mockito.`when`(client.sql(Mockito.anyString()).param("run-a").query(String::class.java).optional()).thenReturn(Optional.of("digest-a"))
        Mockito.`when`(sessions.lockSession("digest-a")).thenReturn(stored)

        assertEquals(stored, JdbcRunSessions(client, sessions).lockOwnerOf("run-a"))
        Mockito.verify(sessions).lockSession("digest-a")
    }

    @Test
    fun scn004_aRunThatTheDatabaseDoesNotKnowHasNoSessionAndLocksNothing() {
        Mockito.`when`(client.sql(Mockito.anyString()).param("run-zz").query(String::class.java).optional()).thenReturn(Optional.empty())

        assertNull(JdbcRunSessions(client, sessions).lockOwnerOf("run-zz"))
        Mockito.verify(sessions, Mockito.never()).lockSession(Mockito.anyString())
    }

    @Test
    fun scn004_aSessionThatWasRemovedBetweenTheLookupAndTheLockIsNotThere() {
        Mockito.`when`(client.sql(Mockito.anyString()).param("run-a").query(String::class.java).optional()).thenReturn(Optional.of("digest-a"))
        Mockito.`when`(sessions.lockSession("digest-a")).thenReturn(null)

        assertNull(JdbcRunSessions(client, sessions).lockOwnerOf("run-a"))
    }

    @Test
    fun scn004_theRunTravelsAsAParameterOfTheStatement() {
        Mockito.`when`(client.sql(Mockito.anyString()).param("run-a").query(String::class.java).optional()).thenReturn(Optional.empty())

        JdbcRunSessions(client, sessions).lockOwnerOf("run-a")

        val sent = statements().last()
        assertFalse(sent.contains("run-a"))
        assertEquals(1, sent.count { it == '?' })
    }
}
