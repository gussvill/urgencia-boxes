package dev.urgencia.qa

import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaMethodCall
import com.tngtech.archunit.lang.CompositeArchRule
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields
import com.tngtech.archunit.library.GeneralCodingRules
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices
import java.util.concurrent.ConcurrentHashMap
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

    /** What the domain never sees: the framework, the web, persistence, remote calls and the libraries of adapters. */
    private val infrastructure = arrayOf(
        "org.springframework..", "jakarta..", *jdbc, "java.net.http..", "org.apache.kafka..", "io.github.resilience4j..",
    )

    /** The classes of each service, imported once per test run: they do not change while it runs. */
    private val imported = ConcurrentHashMap<String, JavaClasses>()

    /**
     * The production classes of a service: compiled main sources only, no tests and no libraries. Every test of a rule
     * class gets the same import instead of reading and resolving the classes again.
     */
    fun product(module: String): JavaClasses {
        require(module in services) { module }
        return imported.getOrPut(module) {
            ClassFileImporter()
                .withImportOption(ImportOption.DoNotIncludeTests())
                .withImportOption(ImportOption.DoNotIncludeJars())
                .importPackages("dev.urgencia.$module")
                .also { assertTrue(it.size > 0, "No production class of $module was imported") }
        }
    }

    /** Checking the rule against the violators must fail and name every one of them, so the rule is not vacuous. */
    fun assertRejects(rule: ArchRule, vararg violators: Class<*>) {
        val failure = assertThrows<AssertionError> { rule.check(ClassFileImporter().importClasses(*violators)) }
        violators.forEach { type ->
            assertTrue(failure.message.orEmpty().contains(type.name), "${rule.description} did not name ${type.name}")
        }
    }

    /** The positive control: classes that follow the rule are imported, so the check sees them, and pass it. */
    fun assertAccepts(rule: ArchRule, vararg valid: Class<*>) {
        val classes = ClassFileImporter().importClasses(*valid)
        valid.forEach { type -> assertTrue(classes.contain(type), "${type.name} was not imported") }
        rule.check(classes)
    }

    /**
     * The rules read bytecode only: the test class that checks them carries no Spring annotation (a Spring Boot test,
     * a test slice or a context configuration), so no application context starts for it.
     */
    fun assertWithoutSpring(test: Class<*>) {
        val spring = test.annotations.map { it.annotationClass.java.name }.filter { it.startsWith("org.springframework.") }
        assertTrue(spring.isEmpty(), "${test.name} starts Spring through $spring")
    }

    /** The named classes together with the classes the compiler nests in them: companions, lambdas, references. */
    private fun named(names: Collection<String>, description: String) =
        DescribedPredicate.describe<JavaClass>(description) { type -> names.any { type.name == it || type.name.startsWith("$it$") } }

    /**
     * A service is deployed alone: it depends on no other service and on no library outside its stack. A library
     * that only an adapter needs is listed with that adapter, and no other class of the service may reach it.
     */
    fun independent(scope: String, adapters: Map<String, Collection<String>> = emptyMap()): ArchRule {
        val own = classes().that().resideInAPackage("$scope..")
            .should().onlyDependOnClassesThat().resideInAnyPackage("$scope..", *stack, *adapters.keys.toTypedArray())
            .because("each service is built, deployed and replaced on its own")
        return CompositeArchRule.of(listOf(own) + adapters.map { (library, owners) -> libraryOnlyIn(scope, library, owners) })
    }

    /** A library sits behind the port of its adapter, so it can be replaced in one place. */
    fun libraryOnlyIn(scope: String, library: String, adapters: Collection<String>): ArchRule =
        noClasses().that().resideInAPackage("$scope..")
            .and(DescribedPredicate.not(named(adapters, "are the adapters of $library $adapters")))
            .should().dependOnClassesThat().resideInAPackage(library)
            .allowEmptyShould(true)
            .because("only the adapter of a library may change when the library changes")

    /**
     * The domain of a service (its rules and models) never sees the framework, the web, persistence or a remote call,
     * and never reaches a class of the service that does: it talks to the adapters through its own ports.
     */
    fun domainWithoutAdapters(scope: String, domain: Collection<String>): ArchRule {
        val adapter = DescribedPredicate.describe<JavaClass>("are adapters of $scope (classes that use infrastructure)") { type ->
            type.packageName.startsWith(scope) && type.directDependenciesFromSelf.any { dependency ->
                infrastructure.any { pattern -> dependency.targetClass.packageName.startsWith(pattern.removeSuffix("..")) }
            }
        }
        return noClasses().that(named(domain, "are the domain $domain"))
            .should().dependOnClassesThat().resideInAnyPackage(*infrastructure)
            .orShould().dependOnClassesThat(adapter)
            .because("the rules are tested and reasoned about without a container, a database or a network")
    }

    /** Packages of a service never depend on each other in a cycle. */
    fun freeOfCycles(scope: String): ArchRule = slices().matching("$scope.(**)").should().beFreeOfCycles()
        .allowEmptyShould(true)
        .because("a cycle makes two packages one unit that can only change together")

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

    /**
     * The clock is injected: only the wiring reads the wall clock, so a run can use a controlled one. Outside the
     * wiring a class may only fall back to the system clock when it is built (the default of its injected clock), and
     * only the named timers read the monotonic clock to measure a wait; nothing else reads the time.
     */
    fun clockOnlyIn(scope: String, wiring: Collection<String>, timers: Collection<String> = emptyList()): ArchRule {
        val wallClock = DescribedPredicate.describe<JavaMethodCall>(
            "a read of the time other than the default of an injected clock or the monotonic clock of a timer $timers",
        ) { call ->
            val owner = call.target.owner.name
            val name = call.target.name
            val origin = call.origin
            val building = origin.isConstructor || origin.name.startsWith("_init_\$")
            (owner.startsWith("java.time.") && name == "now") ||
                (owner == "java.time.Clock" && name.startsWith("system") && !building) ||
                (owner == "java.lang.System" && name == "currentTimeMillis") ||
                (owner == "java.lang.System" && name == "nanoTime" && timers.none { origin.owner.name == it || origin.owner.name.startsWith("$it$") })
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

    /**
     * The primitives of secrets (keys, MACs, secure draws and the constant-time comparison) are confined to the classes
     * that issue and compare secrets. Any class may fingerprint a request with a digest: a fingerprint is no secret.
     */
    fun cryptoOnlyIn(scope: String, owners: Collection<String>): ArchRule {
        val secretPrimitive = DescribedPredicate.describe<JavaClass>("are primitives of secrets") { type ->
            (type.packageName.startsWith("java.security") || type.packageName.startsWith("javax.crypto")) &&
                type.name != "java.security.MessageDigest"
        }
        return noClasses().that().resideInAPackage("$scope..")
            .and(DescribedPredicate.not(named(owners, "are the owners of secrets $owners")))
            .should().dependOnClassesThat(secretPrimitive)
            .orShould().callMethod(java.security.MessageDigest::class.java, "isEqual", ByteArray::class.java, ByteArray::class.java)
            .because("one place issues and compares secrets, in constant time")
    }
}
