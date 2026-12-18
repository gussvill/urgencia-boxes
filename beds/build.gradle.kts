val testSources = extensions.getByType<SourceSetContainer>().named("test")

// The store of the turns over a real PostgreSQL runs by name. Outside it, test runs the rest of the module.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("recovery") }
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
