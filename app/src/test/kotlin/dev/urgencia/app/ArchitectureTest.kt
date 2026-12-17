package dev.urgencia.app

import dev.urgencia.fixtures.app.ControllerWithJdbc
import dev.urgencia.fixtures.app.ControllerWithTheStore
import dev.urgencia.fixtures.app.DrawsWithJavaUtilRandom
import dev.urgencia.fixtures.app.DrawsWithKotlinRandom
import dev.urgencia.fixtures.app.HashesOutsideTheTokens
import dev.urgencia.fixtures.app.InjectsAField
import dev.urgencia.fixtures.app.LogsWithJavaUtilLogging
import dev.urgencia.fixtures.app.PrintsToTheConsole
import dev.urgencia.fixtures.app.QueriesOutsideTheAdapter
import dev.urgencia.fixtures.app.ReachesTheJdbcAdapter
import dev.urgencia.fixtures.app.ReadsTheWallClock
import dev.urgencia.fixtures.app.RuleThatReadsTheRequest
import dev.urgencia.fixtures.app.UsesALibraryOutsideTheStack
import dev.urgencia.fixtures.app.WritesToSystemOut
import dev.urgencia.qa.ServiceRules
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Dependency rules of the Urgencia service (public API, sessions and import adapter). Every rule is checked on the
 * production classes and, with a fixture that breaks it, shown to fail.
 */
@Tag("architecture")
class ArchitectureTest {
    private val product = ServiceRules.product("app")
    private val scope = "dev.urgencia.app"
    private val fixtures = "dev.urgencia.fixtures.app"

    private fun at(base: String, vararg names: String) = names.map { "$base.$it" }

    @Test
    fun dependsOnNoOtherServiceAndNoLibraryOutsideItsStack() {
        ServiceRules.independent(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.independent(fixtures), UsesALibraryOutsideTheStack::class.java)
    }

    @Test
    fun writesOnlyThroughItsLogger() {
        ServiceRules.noConsoleOrJul(scope).check(product)
        ServiceRules.assertRejects(
            ServiceRules.noConsoleOrJul(fixtures),
            PrintsToTheConsole::class.java, WritesToSystemOut::class.java, LogsWithJavaUtilLogging::class.java,
        )
    }

    @Test
    fun receivesItsCollaboratorsThroughConstructors() {
        ServiceRules.constructorInjection(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.constructorInjection(fixtures), InjectsAField::class.java)
    }

    @Test
    fun neverUsesAPredictableGenerator() {
        ServiceRules.noPredictableRandom(scope).check(product)
        ServiceRules.assertRejects(
            ServiceRules.noPredictableRandom(fixtures), DrawsWithJavaUtilRandom::class.java, DrawsWithKotlinRandom::class.java,
        )
    }

    @Test
    fun onlyTheSessionStoreAdapterUsesJdbc() {
        ServiceRules.jdbcOnlyIn(scope, at(scope, "JdbcSessionStore")).check(product)
        ServiceRules.assertRejects(
            ServiceRules.jdbcOnlyIn(fixtures, at(fixtures, "JdbcSessionStore")), QueriesOutsideTheAdapter::class.java,
        )
    }

    @Test
    fun controllersNeverQueryTheDatabase() {
        ServiceRules.controllersWithoutJdbc(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.controllersWithoutJdbc(fixtures), ControllerWithJdbc::class.java)
    }

    @Test
    fun sessionRulesNeverSeeTheServletRequest() {
        ServiceRules.servletAtTheBoundary(scope, at(scope, "PublicApiBoundaryKt")).check(product)
        ServiceRules.assertRejects(
            ServiceRules.servletAtTheBoundary(fixtures, at(fixtures, "PublicApiBoundaryKt")), RuleThatReadsTheRequest::class.java,
        )
    }

    @Test
    fun onlyTheWiringReadsTheWallClock() {
        ServiceRules.clockOnlyIn(scope, at(scope, "Application")).check(product)
        ServiceRules.assertRejects(ServiceRules.clockOnlyIn(fixtures, at(fixtures, "Application")), ReadsTheWallClock::class.java)
    }

    @Test
    fun theJdbcAdapterIsReachedOnlyThroughTheSessionStorePort() {
        val adapter = "$scope.JdbcSessionStore"
        ServiceRules.onlyReachedBy(scope, adapter, emptyList()).check(product)
        ServiceRules.assertRejects(ServiceRules.onlyReachedBy(fixtures, adapter, emptyList()), ReachesTheJdbcAdapter::class.java)
    }

    @Test
    fun controllersReachSessionsOnlyThroughTheSessionService() {
        val state = at(scope, "SessionStore", "JdbcSessionStore", "SessionTokens")
        ServiceRules.controllersDoNotUse(scope, state).check(product)
        ServiceRules.assertRejects(ServiceRules.controllersDoNotUse(fixtures, state), ControllerWithTheStore::class.java)
    }

    @Test
    fun onlyTheTokenIssuerAndTheCredentialFilterUseCryptography() {
        ServiceRules.cryptoOnlyIn(scope, at(scope, "SessionTokens", "ServiceCredentialFilter")).check(product)
        ServiceRules.assertRejects(
            ServiceRules.cryptoOnlyIn(fixtures, at(fixtures, "SessionTokens", "ServiceCredentialFilter")),
            HashesOutsideTheTokens::class.java,
        )
    }
}
