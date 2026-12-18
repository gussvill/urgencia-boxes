package dev.urgencia.beds

import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAnnotation
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import dev.urgencia.fixtures.beds.ComparesOutsideTheCredentialChecks
import dev.urgencia.fixtures.beds.InjectsTheClockWithASystemDefault
import dev.urgencia.fixtures.beds.PureRule
import dev.urgencia.fixtures.beds.ReachesAnotherService
import dev.urgencia.fixtures.beds.ReachesTheJdbcAdapter
import dev.urgencia.fixtures.beds.RuleThatQueriesAnAdapter
import dev.urgencia.fixtures.beds.UsesASystemClockAfterItIsBuilt
import dev.urgencia.fixtures.beds.ControllerThatEditsTheStoredState
import dev.urgencia.fixtures.beds.ControllerWithJdbc
import dev.urgencia.fixtures.beds.DrawsWithJavaUtilRandom
import dev.urgencia.fixtures.beds.DrawsWithMathRandom
import dev.urgencia.fixtures.beds.InjectsAField
import dev.urgencia.fixtures.beds.PrintsToTheConsole
import dev.urgencia.fixtures.beds.PrivateControlsInEveryProfile
import dev.urgencia.fixtures.beds.QueriesOutsideTheAdapter
import dev.urgencia.fixtures.beds.ReadsTheWallClock
import dev.urgencia.fixtures.beds.SimulatorThatReadsTheRequest
import dev.urgencia.fixtures.beds.SleepsOutsideThePause
import dev.urgencia.fixtures.beds.UsesALibraryOutsideTheStack
import dev.urgencia.fixtures.beds.WritesToSystemErr
import dev.urgencia.qa.ServiceRules
import dev.urgencia.qa.fixtures.cycle.first.First
import dev.urgencia.qa.fixtures.cycle.second.Second
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.web.bind.annotation.RequestMapping

/**
 * Dependency rules of the Camas simulator: the simulation is plain code behind a store port, the private controls
 * exist only in the shared profile, and waits go through the pause seam. Every rule is checked on the production
 * classes and, with a fixture that breaks it, shown to fail.
 */
@Tag("architecture")
class ArchitectureTest {
    private val product = ServiceRules.product("beds")
    private val scope = "dev.urgencia.beds"
    private val fixtures = "dev.urgencia.fixtures.beds"

    private fun at(base: String, vararg names: String) = names.map { "$base.$it" }

    /** Only the pause seam may block a thread; a simulated wait elsewhere could not be shortened by the tests. */
    private fun sleepsOnlyInThePause(base: String): ArchRule = noClasses().that().resideInAPackage("$base..")
        .and(DescribedPredicate.describe<JavaClass>("are not the pause seam") { !it.name.startsWith("$base.Pause") })
        .should().callMethod(Thread::class.java, "sleep", Long::class.javaPrimitiveType)
        .because("tests replace the pause; a direct sleep would make them wait for real")

    /** A route under /internal is registered only in the shared profile, behind the service credential. */
    private fun privateControlsOnlyWhenShared(base: String): ArchRule {
        val internal = DescribedPredicate.describe<JavaClass>("map routes under /internal") { type ->
            type.tryGetAnnotationOfType(RequestMapping::class.java)
                .map { mapping -> (mapping.value + mapping.path).any { it.startsWith("/internal") } }
                .orElse(false)
        }
        val shared = DescribedPredicate.describe<JavaAnnotation<*>>("@ConditionalOnProperty(beds.scope = shared)") { annotation ->
            annotation.rawType.isEquivalentTo(ConditionalOnProperty::class.java) &&
                annotation.`as`(ConditionalOnProperty::class.java).let {
                    (it.name + it.value).toList() == listOf("beds.scope") && it.havingValue == "shared"
                }
        }
        return classes().that().resideInAPackage("$base..").and(internal)
            .should().beAnnotatedWith(shared)
            .because("the isolated profile of the package must not expose the private extensions")
    }

    @Test
    fun dependsOnNoOtherServiceAndNoLibraryOutsideItsStack() {
        ServiceRules.independent(scope).check(product)
        ServiceRules.assertRejects(
            ServiceRules.independent(fixtures), UsesALibraryOutsideTheStack::class.java, ReachesAnotherService::class.java,
        )
    }

    /** The simulation (turns, draws and the state of a run) never reaches the store, the web or the framework. */
    @Test
    fun theSimulationNeverReachesTheFrameworkOrAnAdapter() {
        ServiceRules.domainWithoutAdapters(scope, at(scope, "BedSimulator", "Draws", "RunState")).check(product)
        val rule = ServiceRules.domainWithoutAdapters(fixtures, at(fixtures, "PureRule", "RuleThatQueriesAnAdapter"))
        ServiceRules.assertRejects(rule, RuleThatQueriesAnAdapter::class.java)
        ServiceRules.assertAccepts(rule, PureRule::class.java)
    }

    /**
     * SCN-037 on the bytecode of Camas, read without starting Spring: the simulation reaches no adapter and no class
     * reaches the implementation of another service. The synthetic violations of both rules, apart from the service,
     * are rejected, and the positive control is imported and passes both.
     */
    @Test
    fun scn037_theSimulationReachesNoAdapterNoClassReachesAnotherServiceAndThePositiveControlPasses() {
        ServiceRules.assertWithoutSpring(javaClass)
        ServiceRules.domainWithoutAdapters(scope, at(scope, "BedSimulator", "Draws", "RunState")).check(product)
        ServiceRules.independent(scope).check(product)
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
    fun theStoreAdapterIsReachedOnlyThroughItsPort() {
        val adapter = "$scope.JdbcRunStore"
        ServiceRules.onlyReachedBy(scope, adapter, at(scope, "RunStoreKt")).check(product)
        ServiceRules.assertRejects(ServiceRules.onlyReachedBy(fixtures, adapter, emptyList()), ReachesTheJdbcAdapter::class.java)
    }

    @Test
    fun writesOnlyThroughItsLogger() {
        ServiceRules.noConsoleOrJul(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.noConsoleOrJul(fixtures), PrintsToTheConsole::class.java, WritesToSystemErr::class.java)
    }

    @Test
    fun receivesItsCollaboratorsThroughConstructors() {
        ServiceRules.constructorInjection(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.constructorInjection(fixtures), InjectsAField::class.java)
    }

    @Test
    fun drawsComeFromTheSeedNeverFromAPredictableGenerator() {
        ServiceRules.noPredictableRandom(scope).check(product)
        ServiceRules.assertRejects(
            ServiceRules.noPredictableRandom(fixtures), DrawsWithJavaUtilRandom::class.java, DrawsWithMathRandom::class.java,
        )
    }

    @Test
    fun onlyTheStoreAdapterAndItsWiringUseJdbc() {
        val adapters = listOf("JdbcRunStore", "RunStoreKt", "BedsSimulatorConfiguration")
        ServiceRules.jdbcOnlyIn(scope, at(scope, *adapters.toTypedArray())).check(product)
        ServiceRules.assertRejects(
            ServiceRules.jdbcOnlyIn(fixtures, at(fixtures, *adapters.toTypedArray())), QueriesOutsideTheAdapter::class.java,
        )
    }

    @Test
    fun controllersNeverQueryTheDatabase() {
        ServiceRules.controllersWithoutJdbc(scope).check(product)
        ServiceRules.assertRejects(ServiceRules.controllersWithoutJdbc(fixtures), ControllerWithJdbc::class.java)
    }

    @Test
    fun theSimulationNeverSeesTheServletRequest() {
        ServiceRules.servletAtTheBoundary(scope, emptyList()).check(product)
        ServiceRules.assertRejects(ServiceRules.servletAtTheBoundary(fixtures, emptyList()), SimulatorThatReadsTheRequest::class.java)
    }

    /** The availability check and the memory store only default to the system clock when they are built. */
    @Test
    fun turnsNeverReadTheWallClock() {
        ServiceRules.clockOnlyIn(scope, emptyList()).check(product)
        val rule = ServiceRules.clockOnlyIn(fixtures, emptyList())
        ServiceRules.assertRejects(rule, ReadsTheWallClock::class.java, UsesASystemClockAfterItIsBuilt::class.java)
        ServiceRules.assertAccepts(rule, InjectsTheClockWithASystemDefault::class.java)
    }

    @Test
    fun simulatedWaitsGoThroughThePauseSeam() {
        sleepsOnlyInThePause(scope).check(product)
        ServiceRules.assertRejects(sleepsOnlyInThePause(fixtures), SleepsOutsideThePause::class.java)
    }

    @Test
    fun privateControlsExistOnlyInTheSharedProfile() {
        privateControlsOnlyWhenShared(scope).check(product)
        ServiceRules.assertRejects(privateControlsOnlyWhenShared(fixtures), PrivateControlsInEveryProfile::class.java)
    }

    @Test
    fun controllersReachTurnsOnlyThroughTheSimulator() {
        val state = at(scope, "JdbcRunStore", "RunState", "Draws")
        ServiceRules.controllersDoNotUse(scope, state).check(product)
        ServiceRules.assertRejects(ServiceRules.controllersDoNotUse(fixtures, state), ControllerThatEditsTheStoredState::class.java)
    }

    @Test
    fun onlyTheCredentialChecksUseCryptography() {
        val owners = listOf("ServiceCredentialFilter", "BedsAvailability")
        ServiceRules.cryptoOnlyIn(scope, at(scope, *owners.toTypedArray())).check(product)
        ServiceRules.assertRejects(
            ServiceRules.cryptoOnlyIn(fixtures, at(fixtures, *owners.toTypedArray())), ComparesOutsideTheCredentialChecks::class.java,
        )
    }
}
