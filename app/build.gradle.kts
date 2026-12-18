dependencies {
    testImplementation("org.yaml:snakeyaml")
    // The consumer of the events (MSG-001). The BOM of Spring Boot manages the version of the client.
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    // A real broker in a container, for integrationTest only.
    testImplementation("org.testcontainers:testcontainers-kafka:2.0.5")
    // The PostgreSQL adapter is tested against a real database (image postgres:18, already in the test image).
    testImplementation("org.testcontainers:testcontainers-postgresql:2.0.5")
}
// kafka-clients 4.4.0, the newest release, pulls in lz4-java and snappy-java at runtime, and both have known vulnerabilities
// that no release of the client fixes yet. The consumer never needs them: the broker keeps the messages uncompressed
// (compression.type in compose.yaml and in KafkaBroker), so it never hands over an lz4 or snappy batch.
configurations.all {
    exclude(group = "at.yawk.lz4", module = "lz4-java")
    exclude(group = "org.xerial.snappy", module = "snappy-java")
}
val root = rootProject.layout.projectDirectory
val ignored = listOf(".git", ".gradle", ".kotlin", "build", "node_modules", "coverage", "dist", "runs")
tasks.withType<Test>().configureEach {
    // Documentation and contract tests also inspect the checkout for copies of the supplied files.
    val checkout = root.asFileTree.matching {
        exclude(ignored.map { "**/$it/**" })
    }
    inputs.files(checkout).withPropertyName("checkout").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("ignoredCheckoutDirectories", ignored.joinToString(","))
    systemProperty("publicContracts", root.dir("contracts").asFile.absolutePath)
}

// The tests that read the two files of the official package are skipped without them. Both the variables and the files
// are inputs of the task that runs them, so exporting them or changing the files runs the task again instead of
// reusing a result that never contrasted them. Neither is required, and the files are not part of the repository.
fun Test.readsTheOfficialPackage() {
    for (variable in listOf("URGENCY_OFFICIAL_EVENTS", "URGENCY_OFFICIAL_EXAMPLES")) {
        val path = officialPath(providers.environmentVariable(variable))
        inputs.property(variable, path.orElse(""))
        inputs.files(path).withPropertyName("$variable.file").withPathSensitivity(PathSensitivity.NONE).optional()
    }
}

// The path that an official variable names. A variable that is set but empty names nothing: Gradle cannot turn an
// empty path into a file, and OfficialPackageContrastTest already counts a blank value as absent.
fun officialPath(variable: Provider<String>): Provider<String> = variable.filter { it.isNotBlank() }

val officialInputsCheck = tasks.register("officialInputsCheck") {
    group = "verification"
    description = "Check that an official variable that is empty declares no input file"
    doLast {
        // The inputs of the tests accept a provider without a value, but not one that holds an empty path.
        for (empty in listOf("", " ", "\t")) {
            val path = officialPath(providers.provider { empty })
            check(!path.isPresent) { "an official variable that is empty still names the path '${path.get()}'" }
        }
        val named = officialPath(providers.provider { "events.jsonl" })
        check(named.isPresent && files(named).files.size == 1) { "an official variable that names a file must declare it" }
    }
}
tasks.named("check") { dependsOn(officialInputsCheck) }

// Tests tagged "postgres" need Docker and a PostgreSQL image. They run in postgresTest, not in test. The queue, the
// replay, the orders, the Kafka delivery and the cases of the console have their own tasks below, so each of their
// classes runs in exactly one task.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres", "queue", "replay", "assignment", "recovery", "integration", "acceptance", "session", "architecture") }
    // OfficialPackageContrastTest reads the two files.
    readsTheOfficialPackage()
}

val testSources = extensions.getByType<SourceSetContainer>().named("test")
tasks.register<Test>("postgresTest") {
    group = "verification"
    description = "Process events against a real PostgreSQL, also across restarts of the application"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    // The database image is the one the Compose stack runs.
    systemProperty("composeFile", rootProject.layout.projectDirectory.file("compose.yaml").asFile.absolutePath)
    // A live database is not a reproducible input, so every run executes.
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
    // PostgresReplayTest contrasts the official day too.
    readsTheOfficialPackage()
}

// The scenarios of the queue and of the replay run on their own, so each one can be asked for by name. Their coverage
// is measured like that of test, because only postgresTest is left out of the instrumentation.
tasks.register<Test>("queueTest") {
    group = "verification"
    description = "Compute the queue, the limits, the rises and the alerts of a live shift"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("queue")
        excludeTags("postgres")
    }
    shouldRunAfter(tasks.named("test"))
}

tasks.register<Test>("replayTest") {
    group = "verification"
    description = "Replay an imported day without changing the live shift"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("replay")
        excludeTags("postgres")
    }
    shouldRunAfter(tasks.named("test"))
    // ReplayImportTest contrasts the official day.
    readsTheOfficialPackage()
}

tasks.register<Test>("assignmentTest") {
    group = "verification"
    description = "Dispatch the first visit and follow its order to a box, over storage in memory"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform { includeTags("assignment") }
    shouldRunAfter(tasks.named("test"))
}

tasks.register<Test>("acceptanceTest") {
    group = "verification"
    description = "Run the explicit cases of the criteria in turns of their own and check their evidence"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform { includeTags("acceptance") }
    shouldRunAfter(tasks.named("test"))
}

tasks.register<Test>("sessionTest") {
    group = "verification"
    description = "Run the cases over HTTP with several sessions and check that each one keeps its own turn"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform { includeTags("session") }
    shouldRunAfter(tasks.named("test"))
}

tasks.register<Test>("recoveryTest") {
    group = "verification"
    description = "Repeat the orders of a run over a real PostgreSQL, with races of tabs, keys and results"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform { includeTags("recovery") }
    // The database image is the one the Compose stack runs.
    systemProperty("composeFile", rootProject.layout.projectDirectory.file("compose.yaml").asFile.absolutePath)
    // A live database is not a reproducible input, so every run executes.
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}

// The classes tagged "integration" need a Kafka broker and a PostgreSQL in containers. Any later task that delivers
// through real services adds its classes with that tag, in this module or in another one, and extends the root task.
tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "Deliver events through a real Kafka broker over a real PostgreSQL, also across restarts of the consumer"
    testClassesDirs = testSources.get().output.classesDirs
    classpath = testSources.get().runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
    // The images of the broker and of the database are the ones the Compose stack runs.
    systemProperty("composeFile", rootProject.layout.projectDirectory.file("compose.yaml").asFile.absolutePath)
    // A live broker and a live database are not reproducible inputs, so every run executes.
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}

// The tests that need Docker must not become a requirement of check: leave them out of the coverage run.
extensions.configure<kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension> {
    currentProject {
        instrumentation {
            disabledForTestTasks.add("postgresTest")
            disabledForTestTasks.add("recoveryTest")
            disabledForTestTasks.add("integrationTest")
        }
    }
}

tasks.register<Test>("architectureTest") {
    description = "Check the dependency rules of the Urgencia service"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("architecture") }
    // A broken rule lists its violations in the message; the log of a rehearsal is all that comes back.
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
pitest {
    // SCN-038: the rules of the queue (R3 order, R4 rise, R7 saturation) and the controls of the boundary (session
    // limits, origin and body guard, session guard, service credential), each with the fast tests that decide it.
    // The gate of mutationTest (qa/mutation) judges the result: every mutant that is not detected must be reviewed.
    targetClasses.set(
        listOf("QueueRules", "QueueEngine", "QueueView", "SessionLimits", "RequestGuard", "SessionGuard", "ServiceCredentialFilter")
            .flatMap { listOf("dev.urgencia.app.$it", "dev.urgencia.app.$it\$*") },
    )
    targetTests.set(
        listOf(
            "QueueProcessorTest", "QueueRulesTest", "ReplayImportTest", "EventProcessorTest", "HistoryViewTest", "QueueApiTest", "OrdersTest",
            "SessionLimitsTest", "SessionBoundaryTest", "ServiceCredentialFilterTest", "ServiceCredentialTest", "PrivateRoutesTest",
        ).map { "dev.urgencia.app.$it" },
    )
    // The minions run the tests like the test task, so they need the contracts folder too.
    jvmArgs.add("-DpublicContracts=" + root.dir("contracts").asFile.absolutePath)
}
