package dev.urgencia.assignments

import dev.urgencia.fixtures.assignments.BreaksCircuitsOutsideTheAdapter
import dev.urgencia.fixtures.assignments.CallsCamasOutsideTheGateway
import dev.urgencia.fixtures.assignments.CircuitAdapter
import dev.urgencia.fixtures.assignments.ComparesOutsideTheCredentialFilter
import dev.urgencia.fixtures.assignments.ControllerWithJdbc
import dev.urgencia.fixtures.assignments.ControllerWithTheStore
import dev.urgencia.fixtures.assignments.DrawsWithKotlinRandom
import dev.urgencia.fixtures.assignments.EngineThatReadsTheRequest
import dev.urgencia.fixtures.assignments.FingerprintsAnOperation
import dev.urgencia.fixtures.assignments.HttpGateway
import dev.urgencia.fixtures.assignments.InjectsAField
import dev.urgencia.fixtures.assignments.InjectsTheClockWithASystemDefault
import dev.urgencia.fixtures.assignments.PrintsToTheConsole
import dev.urgencia.fixtures.assignments.PureRule
import dev.urgencia.fixtures.assignments.QueriesOutsideAnAdapter
import dev.urgencia.fixtures.assignments.ReachesAnotherService
import dev.urgencia.fixtures.assignments.ReachesTheJdbcAdapter
import dev.urgencia.fixtures.assignments.ReadsTheMonotonicClock
import dev.urgencia.fixtures.assignments.ReadsTheSystemTime
import dev.urgencia.fixtures.assignments.ReadsTheWallClock
import dev.urgencia.fixtures.assignments.RuleThatQueriesAnAdapter
import dev.urgencia.fixtures.assignments.UsesALibraryOutsideTheStack
import dev.urgencia.fixtures.assignments.UsesASystemClockAfterItIsBuilt
import dev.urgencia.qa.ServiceRules
import dev.urgencia.qa.fixtures.cycle.first.First
import dev.urgencia.qa.fixtures.cycle.second.Second
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Dependency rules of the Asignaciones service. The engine decides an operation (admission, the budget of three
 * sends, reconciliation and the circuit of the run) against its ports; the HTTP gateways speak to Urgencia and Camas,
 * the JDBC store keeps the operations, Resilience4j decides the circuit behind its adapter and the controller only
 * translates HTTP. Every rule is checked on the production classes and, with a fixture that breaks it, shown to fail.
 */
@Tag("architecture")
class ArchitectureTest {
    private val product = ServiceRules.product("assignments")
    private val scope = "dev.urgencia.assignments"
    private val fixtures = "dev.urgencia.fixtures.assignments"

    private fun at(base: String, vararg names: String) = names.map { "$base.$it" }

    /** The engine of operations and of the circuit, which decide R5 and the protection of a run. */
    private val domain = at(scope, "Assignments", "CircuitBreaker", "RealWait")

    @Test
    fun dependsOnNoOtherServiceAndNoLibraryOutsideItsStack() {
        ServiceRules.independent(scope, mapOf("io.github.resilience4j.." to at(scope, "Resilience4jCircuitBreaker"))).check(product)
        val rule = ServiceRules.independent(fixtures, mapOf("io.github.resilience4j.." to at(fixtures, "CircuitAdapter")))
        ServiceRules.assertRejects(
            rule, UsesALibraryOutsideTheStack::class.java, ReachesAnotherService::class.java, BreaksCircuitsOutsideTheAdapter::class.java,
        )
        ServiceRules.assertAccepts(rule, CircuitAdapter::class.java)
    }

    @Test
    fun onlyTheHttpGatewaysCallUrgenciaAndCamas() {
        ServiceRules.libraryOnlyIn(scope, "java.net.http..", at(scope, "HttpCaller")).check(product)
        val rule = ServiceRules.libraryOnlyIn(fixtures, "java.net.http..", at(fixtures, "HttpGateway"))
        ServiceRules.assertRejects(rule, CallsCamasOutsideTheGateway::class.java)
        ServiceRules.assertAccepts(rule, HttpGateway::class.java)
    }

    @Test
    fun theEngineNeverReachesTheFrameworkOrAnAdapter() {
        ServiceRules.domainWithoutAdapters(scope, domain).check(product)
        val rule = ServiceRules.domainWithoutAdapters(fixtures, at(fixtures, "PureRule", "RuleThatQueriesAnAdapter"))
        ServiceRules.assertRejects(rule, RuleThatQueriesAnAdapter::class.java)
        ServiceRules.assertAccepts(rule, PureRule::class.java)
    }

    /**
     * SCN-037 on the bytecode of Asignaciones, read without starting Spring: the engine reaches no adapter and no class
     * reaches the implementation of another service. The synthetic violations of both rules, apart from the service,
     * are rejected, and the positive control is imported and passes both.
     */
    @Test
    fun scn037_theEngineReachesNoAdapterNoClassReachesAnotherServiceAndThePositiveControlPasses() {
        ServiceRules.assertWithoutSpring(javaClass)
        ServiceRules.domainWithoutAdapters(scope, domain).check(product)
        ServiceRules.independent(scope, mapOf("io.github.resilience4j.." to at(scope, "Resilience4jCircuitBreaker"))).check(product)
        val domainRule = ServiceRules.domainWithoutAdapters(fixtures, at(fixtures, "PureRule", "RuleThatQueriesAnAdapter"))
        val serviceRule = ServiceRules.independent(fixtures)
        ServiceRules.assertRejects(domainRule, RuleThatQueriesAnAdapter::class.java)
        ServiceRules.assertRejects(serviceRule, ReachesAnotherService::class.java)
        ServiceRules.assertAccepts(domainRule, PureRule::class.java)
        ServiceRules.assertAccepts(serviceRule, PureRule::class.java)
    }

    @Test
    fun packagesAreFreeOfCycles() {
        ServiceRules.freeOfCycles(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.freeOfCycles("dev.urgencia.qa.fixtures.cycle"), First::class.java, Second::class.java)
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
    fun onlyTheStoreAdapterUsesJdbc() {
        ServiceRules.jdbcOnlyIn(scope, at(scope, "JdbcAssignmentStore")).check(product)
        ServiceRules.assertRejects(
            ServiceRules.jdbcOnlyIn(fixtures, at(fixtures, "JdbcAssignmentStore")), QueriesOutsideAnAdapter::class.java,
        )
    }

    @Test
    fun theStoreAdapterIsReachedOnlyThroughItsPort() {
        val adapter = "$scope.JdbcAssignmentStore"
        ServiceRules.onlyReachedBy(scope, adapter, emptyList()).check(product)
        ServiceRules.assertRejects(ServiceRules.onlyReachedBy(fixtures, adapter, emptyList()), ReachesTheJdbcAdapter::class.java)
    }

    @Test
    fun controllersNeverQueryTheDatabase() {
        ServiceRules.controllersWithoutJdbc(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.controllersWithoutJdbc(fixtures), ControllerWithJdbc::class.java)
    }

    @Test
    fun controllersReachOperationsOnlyThroughTheEngine() {
        val state = at(scope, "AssignmentStore", "JdbcAssignmentStore", "HttpBeds", "HttpUrgency", "Resilience4jCircuitBreaker")
        ServiceRules.controllersDoNotUse(scope, state).check(product)
        ServiceRules.assertRejects(ServiceRules.controllersDoNotUse(fixtures, state), ControllerWithTheStore::class.java)
    }

    @Test
    fun assignmentRulesNeverSeeTheServletRequest() {
        ServiceRules.servletAtTheBoundary(scope, emptyList()).check(product)
        ServiceRules.assertRejects(ServiceRules.servletAtTheBoundary(fixtures, emptyList()), EngineThatReadsTheRequest::class.java)
    }

    /**
     * The configuration builds the clocks of the engine, the worker and the circuit; the HTTP caller measures the
     * time a call takes on the monotonic clock. Nothing else reads the time.
     */
    @Test
    fun onlyTheWiringReadsTheWallClock() {
        ServiceRules.clockOnlyIn(scope, at(scope, "AssignmentConfiguration"), at(scope, "HttpCaller")).check(product)
        val rule = ServiceRules.clockOnlyIn(fixtures, at(fixtures, "AssignmentConfiguration"), at(fixtures, "HttpCaller"))
        ServiceRules.assertRejects(
            rule,
            ReadsTheWallClock::class.java, ReadsTheSystemTime::class.java,
            UsesASystemClockAfterItIsBuilt::class.java, ReadsTheMonotonicClock::class.java,
        )
        ServiceRules.assertAccepts(rule, InjectsTheClockWithASystemDefault::class.java)
    }

    @Test
    fun onlyTheCredentialFilterHandlesSecrets() {
        ServiceRules.cryptoOnlyIn(scope, at(scope, "ServiceCredentialFilter")).check(product)
        val rule = ServiceRules.cryptoOnlyIn(fixtures, at(fixtures, "ServiceCredentialFilter"))
        ServiceRules.assertRejects(rule, ComparesOutsideTheCredentialFilter::class.java)
        ServiceRules.assertAccepts(rule, FingerprintsAnOperation::class.java)
    }
}
