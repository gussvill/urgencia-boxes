val testSources = extensions.getByType<SourceSetContainer>().named("test")

// The circuit of a run decides with Resilience4j. The platform of Spring Boot does not manage its version.
dependencies {
    "implementation"("io.github.resilience4j:resilience4j-circuitbreaker:2.4.0")
}

// The two suites of the orders run by name. Outside them, test runs the rest of the module.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("assignment", "recovery") }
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
