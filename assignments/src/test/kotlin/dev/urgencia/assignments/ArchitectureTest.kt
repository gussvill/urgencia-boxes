package dev.urgencia.assignments

import dev.urgencia.fixtures.assignments.ControllerWithJdbc
import dev.urgencia.fixtures.assignments.DrawsWithKotlinRandom
import dev.urgencia.fixtures.assignments.EngineThatReadsTheRequest
import dev.urgencia.fixtures.assignments.HashesOutsideTheCredentialFilter
import dev.urgencia.fixtures.assignments.InjectsAField
import dev.urgencia.fixtures.assignments.PrintsToTheConsole
import dev.urgencia.fixtures.assignments.QueriesOutsideAnAdapter
import dev.urgencia.fixtures.assignments.ReadsTheSystemTime
import dev.urgencia.fixtures.assignments.ReadsTheWallClock
import dev.urgencia.fixtures.assignments.UsesALibraryOutsideTheStack
import dev.urgencia.qa.ServiceRules
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Dependency rules of the Asignaciones service. Today it holds the private boundary only (service credential and
 * error document); the rules fix the shape the assignment engine and the Camas connector must keep when they land.
 * Every rule is checked on the production classes and, with a fixture that breaks it, shown to fail.
 */
@Tag("architecture")
class ArchitectureTest {
    private val product = ServiceRules.product("assignments")
    private val scope = "dev.urgencia.assignments"
    private val fixtures = "dev.urgencia.fixtures.assignments"

    private fun at(base: String, vararg names: String) = names.map { "$base.$it" }

    @Test
    fun dependsOnNoOtherServiceAndNoLibraryOutsideItsStack() {
        ServiceRules.independent(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.independent(fixtures), UsesALibraryOutsideTheStack::class.java)
    }

    @Test
    fun writesOnlyThroughItsLogger() {
        ServiceRules.noConsoleOrJul(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.noConsoleOrJul(fixtures), PrintsToTheConsole::class.java)
    }

    @Test
    fun receivesItsCollaboratorsThroughConstructors() {
        ServiceRules.constructorInjection(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.constructorInjection(fixtures), InjectsAField::class.java)
    }

    @Test
    fun neverUsesAPredictableGenerator() {
        ServiceRules.noPredictableRandom(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.noPredictableRandom(fixtures), DrawsWithKotlinRandom::class.java)
    }

    @Test
    fun noClassUsesJdbcOutsideAStorageAdapter() {
        ServiceRules.jdbcOnlyIn(scope, emptyList()).check(product)
        ServiceRules.assertRejects(ServiceRules.jdbcOnlyIn(fixtures, emptyList()), QueriesOutsideAnAdapter::class.java)
    }

    @Test
    fun controllersNeverQueryTheDatabase() {
        ServiceRules.controllersWithoutJdbc(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.controllersWithoutJdbc(fixtures), ControllerWithJdbc::class.java)
    }

    @Test
    fun assignmentRulesNeverSeeTheServletRequest() {
        ServiceRules.servletAtTheBoundary(scope, emptyList()).check(product)
        ServiceRules.assertRejects(ServiceRules.servletAtTheBoundary(fixtures, emptyList()), EngineThatReadsTheRequest::class.java)
    }

    @Test
    fun noClassReadsTheWallClock() {
        ServiceRules.clockOnlyIn(scope, emptyList()).check(product)
        ServiceRules.assertRejects(
            ServiceRules.clockOnlyIn(fixtures, emptyList()), ReadsTheWallClock::class.java, ReadsTheSystemTime::class.java,
        )
    }

    @Test
    fun onlyTheCredentialFilterUsesCryptography() {
        ServiceRules.cryptoOnlyIn(scope, at(scope, "ServiceCredentialFilter")).check(product)
        ServiceRules.assertRejects(
            ServiceRules.cryptoOnlyIn(fixtures, at(fixtures, "ServiceCredentialFilter")), HashesOutsideTheCredentialFilter::class.java,
        )
    }
}
