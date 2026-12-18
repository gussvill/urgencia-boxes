val testSources = extensions.getByType<SourceSetContainer>().named("test")

// The store of the turns over a real PostgreSQL runs by name. Outside it, test runs the rest of the module.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("recovery", "architecture") }
}

tasks.register<Test>("recoveryTest") {
    group = "verification"
    description = "Keep the turns of the simulator in a real PostgreSQL and list them with the clock of the database"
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
    description = "Check the dependency rules of the Camas simulator"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("architecture") }
    // A broken rule lists its violations in the message; the log of a rehearsal is all that comes back.
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
pitest {
    // The simulation of Camas (turns, draws, the state of a run and the idempotency of a key) and the private boundary,
    // each with the fast tests that decide it. The gate of mutationTest (qa/mutation) judges the result:
    // every mutant that is not detected must be reviewed.
    targetClasses.set(
        listOf("BedSimulator", "Draws", "RunState", "ServiceCredentialFilter")
            .flatMap { listOf("dev.urgencia.beds.$it", "dev.urgencia.beds.$it\$*") },
    )
    targetTests.set(
        listOf(
            "BedSimulatorContractTest", "BedsScenarioContractTest", "BedsSessionRunTest", "StoreOutageTest", "BedsHttpContractTest",
            "BedsIsolatedContractTest", "ServiceCredentialFilterTest", "PrivateBoundaryTest",
        ).map { "dev.urgencia.beds.$it" },
    )
}
