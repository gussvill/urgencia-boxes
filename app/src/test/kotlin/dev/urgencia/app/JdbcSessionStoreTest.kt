package dev.urgencia.app

import java.io.File
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.util.unit.DataSize
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * One PostgreSQL per test JVM, migrated by the migrations of the service in its own schema and with its own role. The
 * image is the one the Compose stack runs, read from the file that postgresTest names.
 */
private object SessionDatabase {
    val source: DataSource by lazy {
        val image = File(System.getProperty("composeFile", "compose.yaml")).takeIf { it.isFile }?.readText()
            ?.let { Regex("""image:\s*(postgres:\S+)""").find(it)?.groupValues?.get(1) } ?: "postgres:18"
        // A reference with a digest names the image by the digest alone, which is how Testcontainers reads it.
        val container = PostgreSQLContainer(if ('@' in image) "postgres@" + image.substringAfter('@') else image)
            .withDatabaseName("urgency")
            .withUsername("urgency_app")
            .withPassword("urgency-test-" + UUID.randomUUID())
        container.start()
        val owner = DriverManagerDataSource(container.jdbcUrl, container.username, container.password)
        JdbcClient.create(owner).sql("CREATE SCHEMA urgency AUTHORIZATION urgency_app").update()
        val separator = if ('?' in container.jdbcUrl) "&" else "?"
        val source = DriverManagerDataSource(
            container.jdbcUrl + separator + "currentSchema=urgency", container.username, container.password,
        )
        Flyway.configure().dataSource(source).schemas("urgency").defaultSchema("urgency").createSchemas(false)
            .locations("classpath:db/migration").load().migrate()
        source
    }
}

/**
 * The PostgreSQL adapter of the sessions against a real database: every operation of the port, read back. It needs
 * Docker, so it runs in postgresTest and never in test.
 */
@Tag("postgres")
class JdbcSessionStoreTest {
    private val source = SessionDatabase.source
    private val store = JdbcSessionStore(JdbcClient.create(source), TransactionTemplate(DataSourceTransactionManager(source)))
    private val now = Instant.parse("2026-12-16T12:00:00.123456Z")

    private fun digest() = SessionTokens.digest("session-" + UUID.randomUUID())

    private fun session(digest: String = digest(), opened: Instant = now, seen: Instant = now) =
        StoredSession(digest, opened, seen, Budget(now.minusSeconds(5), 2))

    @Test
    fun aTransactionReturnsItsResultAndUndoesEverythingOnFailure() {
        assertEquals(7, store.transaction { 7 })
        val digest = digest()
        runCatching {
            store.transaction {
                store.addSession(session(digest))
                error("abort")
            }
        }
        assertNull(store.transaction { store.findSession(digest) })
    }

    @Test
    fun theGateKeepsOneSigningKeyAndTheBudgetOfTheOpenings() {
        val key = store.transaction { store.signingKey() }
        assertEquals(32, key.size)
        assertArrayEquals(key, store.transaction { store.signingKey() })
        // The database outlives a test run (mutation testing reruns the tests in one JVM): write a fresh value. Its
        // window ended before now, so the openings of the other tests of this database start a window of their own.
        val budget = Budget(now.minusSeconds((60L..86_400L).random()), (1..59).random())
        store.transaction { store.saveOpenings(budget) }
        assertEquals(budget, store.transaction { store.lockOpenings() })
        assertEquals(budget.used, store.transaction { store.lockOpenings() }.used)
    }

    @Test
    fun anOpeningTokenIsConsumedOnceUntilItExpires() {
        val opening = Opening("nonce-" + UUID.randomUUID(), now)
        assertTrue(store.transaction { store.consume(opening) })
        assertFalse(store.transaction { store.consume(opening) })
        store.transaction { store.removeExpired(Instant.EPOCH, Instant.EPOCH, now.minusSeconds(1)) }
        assertFalse(store.transaction { store.consume(opening) }, "a token that has not expired stays consumed")
        store.transaction { store.removeExpired(Instant.EPOCH, Instant.EPOCH, now) }
        assertTrue(store.transaction { store.consume(opening) }, "an expired token is forgotten")
    }

    @Test
    fun aSessionIsStoredUpdatedAndRemoved() {
        val stored = session()
        store.transaction { store.addSession(stored) }
        assertEquals(stored, store.transaction { store.findSession(stored.digest) })
        assertEquals(stored, store.transaction { store.lockSession(stored.digest) })
        val later = stored.copy(lastSeenAt = now.plusSeconds(30), writes = Budget(now.plusSeconds(10), 4))
        store.transaction { store.saveSession(later) }
        assertEquals(later, store.transaction { store.lockSession(stored.digest) })
        store.transaction { store.removeSession(stored.digest) }
        assertNull(store.transaction { store.findSession(stored.digest) })
        assertNull(store.transaction { store.lockSession(stored.digest) })
    }

    @Test
    fun expiredSessionsAreRemovedByIdlenessOrByAge() {
        val idle = session(seen = now.minusSeconds(3600))
        val old = session(opened = now.minusSeconds(4 * 3600), seen = now)
        val live = session(opened = now.minusSeconds(60), seen = now.minusSeconds(10))
        store.transaction { listOf(idle, old, live).forEach(store::addSession) }
        store.transaction { store.removeExpired(now.minusSeconds(3600), now.minusSeconds(4 * 3600), now) }
        assertNull(store.transaction { store.findSession(idle.digest) })
        assertNull(store.transaction { store.findSession(old.digest) })
        assertEquals(live, store.transaction { store.findSession(live.digest) })
    }

    @Test
    fun theActiveRunIsTheHighestOrdinalAndRunsBelongToTheirSession() {
        val owner = session().also { store.transaction { store.addSession(it) } }
        val other = session().also { store.transaction { store.addSession(it) } }
        val first = Run("run-" + UUID.randomUUID(), 1, 0)
        val second = Run("run-" + UUID.randomUUID(), 2, 3)
        store.transaction {
            store.addRun(owner.digest, first)
            store.addRun(owner.digest, second)
        }
        assertEquals(second, store.transaction { store.activeRun(owner.digest) })
        assertEquals(3, store.transaction { store.activeRun(owner.digest) }.revision)
        assertEquals(first, store.transaction { store.ownedRun(owner.digest, first.runId) })
        assertNull(store.transaction { store.ownedRun(other.digest, first.runId) })
    }

    @Test
    fun onlyTheOriginalBrowserCanRotateAnExpiredSessionAndRecoverItsRunsAndReplies() {
        val clock = EventScenariosTest.Ticking(now)
        val sessions = Sessions(store, clock, SessionLimits(60, 60, 20, DataSize.ofKilobytes(16), DataSize.ofMegabytes(2)))
        fun open(previous: String? = null, proof: String? = null) =
            sessions.open(previous, sessions.bootstrap(previous).csrfToken, proof)
        val original = open()
        val owner = SessionTokens.digest(original.cookie)
        val run = Run("run-" + UUID.randomUUID(), 2, 2)
        val action = RecordedAction(SessionTokens.digest("event"), run)
        val jdbc = JdbcClient.create(source)
        store.transaction {
            store.addRun(owner, run)
            store.recordAction(owner, "original-event", action)
            jdbc.sql("INSERT INTO event_reply VALUES (?, 'original-event', 200, '{}')").param(owner).update()
        }
        clock.now = now.plusSeconds(7200)
        assertEquals(401, assertThrows(ApiFailure::class.java) { sessions.authenticate(original.cookie, null, false) }.status)
        val outsider = open()
        assertFalse(open(original.cookie, outsider.recovery).access.run == run)
        assertFalse(open(original.cookie).access.run == run)
        val resumed = open(original.cookie, original.recovery)
        val newOwner = SessionTokens.digest(resumed.cookie)
        assertEquals(run, resumed.access.run)
        assertNull(store.findSession(owner))
        assertNull(store.ownedRun(SessionTokens.digest(outsider.cookie), run.runId))
        assertEquals(action, store.recordedAction(newOwner, "original-event"))
        assertEquals(200, jdbc.sql("SELECT status FROM event_reply WHERE session_digest = ?").param(newOwner).query(Int::class.java).single())
        clock.now = clock.now.plusSeconds(301)
        assertFalse(open(original.cookie, original.recovery).access.run == run)
        assertEquals(run, sessions.bootstrap(resumed.cookie).run)
        clock.now = clock.now.plusSeconds(12 * 3600)
        assertFalse(open(resumed.cookie, resumed.recovery).access.run == run)
        assertNull(store.findSession(newOwner))
    }

    @Test
    fun aBrowserThatLostTheAnswerOfItsRecoveryAsksAgainWithTheSameCookies() {
        val clock = EventScenariosTest.Ticking(now)
        val sessions = Sessions(store, clock, SessionLimits(60, 60, 20, DataSize.ofKilobytes(16), DataSize.ofMegabytes(2)))
        fun open(previous: OpenedSession? = null, proof: String? = previous?.recovery) =
            sessions.open(previous?.cookie, sessions.bootstrap(previous?.cookie).csrfToken, proof)
        val original = open()
        val run = Run("run-" + UUID.randomUUID(), 2, 2)
        store.transaction { store.addRun(SessionTokens.digest(original.cookie), run) }
        clock.now = now.plusSeconds(7200)

        val lost = open(original)
        val second = open(original)
        assertEquals(listOf(run, run), listOf(lost.access.run, second.access.run))
        assertNull(sessions.bootstrap(lost.cookie).run, "only the last answer opens the shift")
        assertFalse(open(original, null).access.run == run, "without the recovery cookie nothing comes back")
        val third = open(lost)
        assertEquals(run, third.access.run, "the cookies of an answer that arrived late lead to the same shift")

        val clean = sessions.open(third.cookie, third.access.csrfToken, third.recovery)
        assertFalse(clean.access.run == run)
        assertFalse(open(original).access.run == run, "a shift that its person replaced does not come back")
    }

    @Test
    fun aSessionWithoutRunsLeftToStartOpensACleanOne() {
        val clock = EventScenariosTest.Ticking(now)
        val sessions = Sessions(store, clock, SessionLimits(60, 60, 2, DataSize.ofKilobytes(16), DataSize.ofMegabytes(2)))
        val original = sessions.open(null, sessions.bootstrap(null).csrfToken)
        store.transaction { store.addRun(SessionTokens.digest(original.cookie), Run("run-" + UUID.randomUUID(), 2, 2)) }
        clock.now = now.plusSeconds(7200)
        val next = sessions.open(original.cookie, sessions.bootstrap(original.cookie).csrfToken, original.recovery)
        assertEquals(listOf(1, 0), requireNotNull(next.access.run).let { listOf(it.ordinal, it.revision) })
    }

    @Test
    fun anActionIsRecordedOncePerKeyWithItsRun() {
        val owner = session().also { store.transaction { store.addSession(it) } }
        val run = Run("run-" + UUID.randomUUID(), 1, 2)
        store.transaction { store.addRun(owner.digest, run) }
        val action = RecordedAction(SessionTokens.digest("POST /api/v1/scenarios empty"), run)
        store.transaction { store.recordAction(owner.digest, "key-1", action) }
        assertEquals(action, store.transaction { store.recordedAction(owner.digest, "key-1") })
        assertNull(store.transaction { store.recordedAction(owner.digest, "key-2") })
    }
}
