val testSources = extensions.getByType<SourceSetContainer>().named("test")

// The circuit of a run decides with Resilience4j. The platform of Spring Boot does not manage its version.
dependencies {
    "implementation"("io.github.resilience4j:resilience4j-circuitbreaker:2.4.0")
    "testImplementation"("org.yaml:snakeyaml")
}

// The contract tests read the private contract of the service.
tasks.withType<Test>().configureEach {
    val contracts = rootProject.layout.projectDirectory.dir("contracts")
    inputs.dir(contracts).withPropertyName("contracts").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("publicContracts", contracts.asFile.absolutePath)
}

// The two suites of the orders run by name. Outside them, test runs the rest of the module.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("assignment", "recovery", "architecture") }
}

tasks.register<Test>("assignmentTest") {
    group = "verification"
    description = "Send each order within its budget, with one key and one holder, over storage in memory"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform { includeTags("assignment") }
    shouldRunAfter(tasks.named("test"))
}

tasks.register<Test>("recoveryTest") {
    group = "verification"
    description = "Repeat the orders over a real PostgreSQL and recover them after stops, races and outages"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform { includeTags("recovery") }
    // The database image is the one the Compose stack runs.
    systemProperty("composeFile", rootProject.layout.projectDirectory.file("compose.yaml").asFile.absolutePath)
    // A live database is not a reproducible input, so every run executes.
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}

// The tests that need Docker must not become a requirement of check: leave them out of the coverage run.
extensions.configure<kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension> {
    currentProject {
        instrumentation {
            disabledForTestTasks.add("recoveryTest")
        }
    }
}

tasks.register<Test>("architectureTest") {
    description = "Check the dependency rules of the Asignaciones service"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("architecture") }
    // A broken rule lists its violations in the message; the log of a rehearsal is all that comes back.
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
pitest {
    // SCN-038: the budget of an operation (R5: three sends with one key, the attempt consumed before each send, the
    // doubt that ends it), the protection of a run and the private boundary, each with the fast tests that decide it.
    // The gate of mutationTest (qa/mutation) judges the result: every mutant that is not detected must be reviewed.
    targetClasses.set(
        listOf("Assignments", "CircuitBreaker", "RealWait", "ServiceCredentialFilter")
            .flatMap { listOf("dev.urgencia.assignments.$it", "dev.urgencia.assignments.$it\$*") },
    )
    // What the engine does besides spending the budget stays with assignmentTest: the admission of an order, the
    // delivery of its results to Urgencia, the reading that settles a doubt (reconcile, the holder of a list), the
    // release of a box, the change of the simulator and the resume after a hold. None of them sends a reservation.
    excludedMethods.addAll(
        listOf(
            "admit*", "known", "deliverAll*", "reconcile*", "conclude", "apply", "holder", "free", "getOpen", "release*",
            "simulate*", "lift*", "permitted*",
        ),
    )
    targetTests.set(
        listOf(
            "AssignmentsTest", "AssignmentsAfterAStopTest", "AssignmentWorkerTest", "AssignmentsApiTest", "CircuitBreakerTest",
            "ServiceCredentialFilterTest", "PrivateBoundaryTest",
        )
            .map { "dev.urgencia.assignments.$it" },
    )
}
