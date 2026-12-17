package dev.urgencia.qa

import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaMethodCall
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields
import com.tngtech.archunit.library.GeneralCodingRules
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows

/**
 * Architecture rules shared by the three services. Every rule applies to the classes of one package tree (the
 * scope): a service checks its production classes with it, and a fixture package outside the component scan of the
 * service proves that the rule fails when it is broken.
 */
object ServiceRules {
    private val services = setOf("app", "assignments", "beds")

    /** Libraries a service may build on. Anything else, another service included, is a new coupling. */
    private val stack = arrayOf(
        "java..", "javax..", "kotlin..", "org.jetbrains.annotations..", "org.springframework..", "jakarta..",
        "tools.jackson..", "com.fasterxml.jackson.annotation..", "org.slf4j..",
    )

    private val jdbc = arrayOf("org.springframework.jdbc..", "java.sql..", "javax.sql..")

    /** The production classes of a service: compiled main sources only, no tests and no libraries. */
    fun product(module: String): JavaClasses {
        require(module in services) { module }
        return ClassFileImporter()
            .withImportOption(ImportOption.DoNotIncludeTests())
            .withImportOption(ImportOption.DoNotIncludeJars())
            .importPackages("dev.urgencia.$module")
            .also { assertTrue(it.size > 0, "No production class of $module was imported") }
    }

    /** Checking the rule against the violators must fail and name every one of them, so the rule is not vacuous. */
    fun assertRejects(rule: ArchRule, vararg violators: Class<*>) {
        val failure = assertThrows<AssertionError> { rule.check(ClassFileImporter().importClasses(*violators)) }
        violators.forEach { type ->
            assertTrue(failure.message.orEmpty().contains(type.name), "${rule.description} did not name ${type.name}")
        }
    }

    private fun named(names: Collection<String>, description: String) =
        DescribedPredicate.describe<JavaClass>(description) { it.name in names }

    /** A service is deployed alone: it depends on no other service and on no library outside its stack. */
    fun independent(scope: String): ArchRule = classes().that().resideInAPackage("$scope..")
        .should().onlyDependOnClassesThat().resideInAnyPackage("$scope..", *stack)
        .because("each service is built, deployed and replaced on its own")

    /** Logs go through SLF4J. Standard streams and java.util.logging bypass the logging of the deployment. */
    fun noConsoleOrJul(scope: String): ArchRule = noClasses().that().resideInAPackage("$scope..")
        .should(GeneralCodingRules.ACCESS_STANDARD_STREAMS)
        .orShould().callMethodWhere(
            DescribedPredicate.describe<JavaMethodCall>("Kotlin console output") { it.target.owner.name == "kotlin.io.ConsoleKt" },
        )
        .orShould().dependOnClassesThat().resideInAPackage("java.util.logging..")
        .because("only the logger of the service writes, and it never prints request data")

    /**
     * Collaborators come through the constructor, so every dependency is visible and final. A constructor property
     * keeps its annotation on the final backing field as well, so only fields that can be assigned later count.
     */
    fun constructorInjection(scope: String): ArchRule = noFields().that().areDeclaredInClassesThat().resideInAPackage("$scope..")
        .and().areNotFinal()
        .should(GeneralCodingRules.BE_ANNOTATED_WITH_AN_INJECTION_ANNOTATION)
        .allowEmptyShould(true)
        .because("field injection hides dependencies and allows partially built objects")

    /** Tokens, keys and draws use a secure generator or a deterministic seed, never a predictable generator. */
    fun noPredictableRandom(scope: String): ArchRule = noClasses().that().resideInAPackage("$scope..")
        .should().dependOnClassesThat().haveFullyQualifiedName("java.util.Random")
        .orShould().dependOnClassesThat().haveFullyQualifiedName("kotlin.random.Random")
        .orShould().dependOnClassesThat().haveFullyQualifiedName("kotlin.random.Random\$Default")
        .orShould().callMethod(Math::class.java, "random")
        .because("a predictable generator would make session and service secrets guessable")

    /** JDBC belongs to the storage adapters; the rest of the service never sees the database. */
    fun jdbcOnlyIn(scope: String, adapters: Collection<String>): ArchRule = noClasses().that().resideInAPackage("$scope..")
        .and(DescribedPredicate.not(named(adapters, "are the storage adapters $adapters")))
        .should().dependOnClassesThat().resideInAnyPackage(*jdbc)
        .because("storage is an adapter behind a port")

    /** HTTP controllers delegate: they never reach the database themselves. */
    fun controllersWithoutJdbc(scope: String): ArchRule = noClasses().that().resideInAPackage("$scope..")
        .and().areAnnotatedWith(org.springframework.web.bind.annotation.RestController::class.java)
        .should().dependOnClassesThat().resideInAnyPackage(*jdbc)
        .allowEmptyShould(true)
        .because("a controller translates HTTP; storage belongs to the adapters")

    /**
     * The Servlet API stays at the web boundary: controllers, advices, configuration, filters, interceptors, the
     * error controller and the named request helpers. Rules and models never see a request.
     */
    fun servletAtTheBoundary(scope: String, helpers: Collection<String>): ArchRule {
        val boundary = DescribedPredicate.describe<JavaClass>("are web boundary classes") { type ->
            type.name in helpers ||
                type.isAnnotatedWith(org.springframework.web.bind.annotation.RestController::class.java) ||
                type.isAnnotatedWith(org.springframework.web.bind.annotation.RestControllerAdvice::class.java) ||
                type.isAnnotatedWith(org.springframework.context.annotation.Configuration::class.java) ||
                type.isAssignableTo(jakarta.servlet.Filter::class.java) ||
                type.isAssignableTo(org.springframework.web.servlet.HandlerInterceptor::class.java) ||
                type.isAssignableTo(org.springframework.boot.webmvc.error.ErrorController::class.java)
        }
        return noClasses().that().resideInAPackage("$scope..").and(DescribedPredicate.not(boundary))
            .should().dependOnClassesThat().resideInAPackage("jakarta.servlet..")
            .because("rules and models are tested and reused without a web container")
    }

    /** The clock is injected: only the wiring reads the wall clock, so a run can use a controlled one. */
    fun clockOnlyIn(scope: String, wiring: Collection<String>): ArchRule {
        val wallClock = DescribedPredicate.describe<JavaMethodCall>("a read of the wall clock") { call ->
            val owner = call.target.owner.name
            (owner.startsWith("java.time.") && call.target.name == "now") ||
                (owner == "java.time.Clock" && call.target.name.startsWith("system")) ||
                (owner == "java.lang.System" && call.target.name in setOf("currentTimeMillis", "nanoTime"))
        }
        return noClasses().that().resideInAPackage("$scope..")
            .and(DescribedPredicate.not(named(wiring, "are the clock wiring $wiring")))
            .should().callMethodWhere(wallClock)
            .because("sessions and turns are tested with a controlled clock")
    }

    /** Only the listed classes may reach [target]; everything else goes through its port. */
    fun onlyReachedBy(scope: String, target: String, allowed: Collection<String>): ArchRule =
        noClasses().that().resideInAPackage("$scope..")
            .and(DescribedPredicate.not(named(allowed + target, "are $target or its wiring $allowed")))
            .should().dependOnClassesThat().haveFullyQualifiedName(target)
            .because("$target is an adapter; callers depend on its port")

    /** Controllers translate HTTP and delegate to the service; they never hold the listed collaborators. */
    fun controllersDoNotUse(scope: String, collaborators: Collection<String>): ArchRule =
        noClasses().that().resideInAPackage("$scope..")
            .and().areAnnotatedWith(org.springframework.web.bind.annotation.RestController::class.java)
            .should().dependOnClassesThat(named(collaborators, "are any of $collaborators"))
            .allowEmptyShould(true)
            .because("a controller reaches state only through the service that owns it")

    /** Cryptographic primitives are confined to the classes that issue and compare secrets. */
    fun cryptoOnlyIn(scope: String, owners: Collection<String>): ArchRule = noClasses().that().resideInAPackage("$scope..")
        .and(DescribedPredicate.not(named(owners, "are the owners of secrets $owners")))
        .should().dependOnClassesThat().resideInAnyPackage("java.security..", "javax.crypto..")
        .because("one place issues and compares secrets, in constant time")
}
