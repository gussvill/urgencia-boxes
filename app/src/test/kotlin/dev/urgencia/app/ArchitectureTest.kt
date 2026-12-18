package dev.urgencia.app

import dev.urgencia.fixtures.app.ComparesOutsideTheTokens
import dev.urgencia.fixtures.app.ControllerWithJdbc
import dev.urgencia.fixtures.app.ControllerWithTheStore
import dev.urgencia.fixtures.app.DrawsWithJavaUtilRandom
import dev.urgencia.fixtures.app.DrawsWithKotlinRandom
import dev.urgencia.fixtures.app.FingerprintsARequest
import dev.urgencia.fixtures.app.InjectsAField
import dev.urgencia.fixtures.app.InjectsTheClockWithASystemDefault
import dev.urgencia.fixtures.app.KafkaAdapter
import dev.urgencia.fixtures.app.LogsWithJavaUtilLogging
import dev.urgencia.fixtures.app.PrintsToTheConsole
import dev.urgencia.fixtures.app.QueriesOutsideTheAdapter
import dev.urgencia.fixtures.app.PureRule
import dev.urgencia.fixtures.app.ReachesAnotherService
import dev.urgencia.fixtures.app.ReachesTheJdbcAdapter
import dev.urgencia.fixtures.app.ReadsKafkaRecordsOutsideTheListener
import dev.urgencia.fixtures.app.ReadsTheMonotonicClock
import dev.urgencia.fixtures.app.ReadsTheWallClock
import dev.urgencia.fixtures.app.RuleThatQueriesAnAdapter
import dev.urgencia.fixtures.app.RuleThatReadsTheRequest
import dev.urgencia.fixtures.app.SignsOutsideTheTokens
import dev.urgencia.fixtures.app.UsesALibraryOutsideTheStack
import dev.urgencia.fixtures.app.UsesASystemClockAfterItIsBuilt
import dev.urgencia.fixtures.app.WritesToSystemOut
import dev.urgencia.qa.ServiceRules
import dev.urgencia.qa.fixtures.cycle.first.First
import dev.urgencia.qa.fixtures.cycle.second.Second
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Dependency rules of the Urgencia service (public API, sessions, queue, orders to Asignaciones and the Kafka and
 * import adapters). Every rule is checked on the production classes and, with a fixture that breaks it, shown to fail.
 */
@Tag("architecture")
class ArchitectureTest {
    private val product = ServiceRules.product("app")
    private val scope = "dev.urgencia.app"
    private val fixtures = "dev.urgencia.fixtures.app"

    private fun at(base: String, vararg names: String) = names.map { "$base.$it" }

    /**
     * Kafka is reached only by its listener and its configuration, so the intake behind them is plain code; only the
     * gateway of the relay calls Asignaciones over HTTP.
     */
    private val libraries = mapOf(
        "java.net.http.." to at(scope, "HttpAssignments"),
        "org.apache.kafka.." to at(scope, "KafkaEventListener"),
        "org.springframework.kafka.." to at(scope, "KafkaEventListener", "KafkaIntakeConfiguration"),
    )

    /** The rules of the queue (R3, R4, R7), of the visits and of the orders, and the views built from them. */
    private val domain = at(
        scope, "QueueRules", "QueueEngine", "QueueView", "VisitFlow", "HistoryView", "Board", "OrderLedger", "OrderTracker", "OrderView",
    )

    /** Each store adapter and the configuration classes that build it; everything else uses the port. */
    private fun adapters(base: String) = mapOf(
        "JdbcSessionStore" to emptyList(),
        "JdbcEventStore" to at(base, "QueueConfiguration", "CaseConfiguration"),
        "JdbcOrderStore" to at(base, "OrderConfiguration", "QueueConfiguration"),
        "JdbcQueueStore" to at(base, "QueueConfiguration"),
        "JdbcRunSessions" to at(base, "KafkaIntakeConfiguration"),
        "JdbcCaseStore" to at(base, "CaseConfiguration"),
    )

    @Test
    fun dependsOnNoOtherServiceAndNoLibraryOutsideItsStack() {
        ServiceRules.independent(scope, libraries).check(product)
        val rule = ServiceRules.independent(fixtures, mapOf("org.apache.kafka.." to at(fixtures, "KafkaAdapter")))
        ServiceRules.assertRejects(
            rule, UsesALibraryOutsideTheStack::class.java, ReachesAnotherService::class.java, ReadsKafkaRecordsOutsideTheListener::class.java,
        )
        ServiceRules.assertAccepts(rule, KafkaAdapter::class.java)
    }

    @Test
    fun theDomainNeverReachesTheFrameworkOrAnAdapter() {
        ServiceRules.domainWithoutAdapters(scope, domain).check(product)
        val rule = ServiceRules.domainWithoutAdapters(fixtures, at(fixtures, "PureRule", "RuleThatQueriesAnAdapter"))
        ServiceRules.assertRejects(rule, RuleThatQueriesAnAdapter::class.java)
        ServiceRules.assertAccepts(rule, PureRule::class.java)
    }

    /**
     * SCN-037 on the bytecode of Urgencia, read without starting Spring: the domain reaches no adapter and no class
     * reaches the implementation of another service. The synthetic violations of both rules, apart from the service,
     * are rejected, and the positive control is imported and passes both.
     */
    @Test
    fun scn037_theDomainReachesNoAdapterNoClassReachesAnotherServiceAndThePositiveControlPasses() {
        ServiceRules.assertWithoutSpring(javaClass)
        ServiceRules.domainWithoutAdapters(scope, domain).check(product)
        ServiceRules.independent(scope, libraries).check(product)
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
    fun onlyTheStoreAdaptersAndTheirWiringUseJdbc() {
        val stores = adapters(scope).keys.map { "$scope.$it" } + at(scope, "KafkaIntakeConfiguration")
        ServiceRules.jdbcOnlyIn(scope, stores).check(product)
        ServiceRules.assertRejects(
            ServiceRules.jdbcOnlyIn(fixtures, adapters(fixtures).keys.map { "$fixtures.$it" }), QueriesOutsideTheAdapter::class.java,
        )
    }

    @Test
    fun controllersNeverQueryTheDatabase() {
        ServiceRules.controllersWithoutJdbc(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.controllersWithoutJdbc(fixtures), ControllerWithJdbc::class.java)
    }

    /** Besides controllers, filters and configuration, the request helpers and the run scope read the request. */
    @Test
    fun rulesNeverSeeTheServletRequest() {
        val helpers = listOf("PublicApiBoundaryKt", "OrderRoutes", "RunScope", "SessionRunScope")
        ServiceRules.servletAtTheBoundary(scope, at(scope, *helpers.toTypedArray())).check(product)
        ServiceRules.assertRejects(
            ServiceRules.servletAtTheBoundary(fixtures, at(fixtures, *helpers.toTypedArray())), RuleThatReadsTheRequest::class.java,
        )
    }

    /**
     * The application builds the clock; the event, queue and replay services fall back to the system clock only when
     * no clock is injected. The relay of orders measures how long an operation stays silent on the monotonic clock.
     */
    @Test
    fun onlyTheWiringReadsTheWallClock() {
        ServiceRules.clockOnlyIn(scope, at(scope, "Application"), at(scope, "OrderRelay")).check(product)
        val rule = ServiceRules.clockOnlyIn(fixtures, at(fixtures, "Application"), at(fixtures, "OrderRelay"))
        ServiceRules.assertRejects(
            rule, ReadsTheWallClock::class.java, UsesASystemClockAfterItIsBuilt::class.java, ReadsTheMonotonicClock::class.java,
        )
        ServiceRules.assertAccepts(rule, InjectsTheClockWithASystemDefault::class.java)
    }

    @Test
    fun theJdbcAdaptersAreReachedOnlyThroughTheirPorts() {
        adapters(scope).forEach { (adapter, wiring) -> ServiceRules.onlyReachedBy(scope, "$scope.$adapter", wiring).check(product) }
        ServiceRules.assertRejects(
            ServiceRules.onlyReachedBy(fixtures, "$scope.JdbcSessionStore", emptyList()), ReachesTheJdbcAdapter::class.java,
        )
    }

    @Test
    fun controllersReachSessionsOnlyThroughTheSessionService() {
        val state = at(scope, "SessionStore", "JdbcSessionStore", "SessionTokens")
        ServiceRules.controllersDoNotUse(scope, state).check(product)
        ServiceRules.assertRejects(ServiceRules.controllersDoNotUse(fixtures, state), ControllerWithTheStore::class.java)
    }

    /** Request fingerprints are digests anyone may compute; keys, MACs and constant-time comparisons are confined. */
    @Test
    fun onlyTheTokenIssuerAndTheCredentialFilterHandleSecrets() {
        ServiceRules.cryptoOnlyIn(scope, at(scope, "SessionTokens", "ServiceCredentialFilter")).check(product)
        val rule = ServiceRules.cryptoOnlyIn(fixtures, at(fixtures, "SessionTokens", "ServiceCredentialFilter"))
        ServiceRules.assertRejects(rule, ComparesOutsideTheTokens::class.java, SignsOutsideTheTokens::class.java)
        ServiceRules.assertAccepts(rule, FingerprintsARequest::class.java)
    }
}
