dependencies {
    testImplementation("org.yaml:snakeyaml")
}
tasks.withType<Test>().configureEach {
    val root = rootProject.layout.projectDirectory
    // Documentation and contract tests also inspect the checkout for copies of the supplied files.
    val ignored = listOf(".git", ".gradle", ".kotlin", "build", "node_modules", "coverage", "dist", "runs")
    val checkout = root.asFileTree.matching {
        exclude(ignored.map { "**/$it/**" })
    }
    inputs.files(checkout).withPropertyName("checkout").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("ignoredCheckoutDirectories", ignored.joinToString(","))
    systemProperty("publicContracts", root.dir("contracts").asFile.absolutePath)
    // The official day is contrasted only when these variables name its two files, which stay outside the repository.
    // They are inputs of the task, so naming other files runs the tests again instead of reusing an earlier result.
    listOf("URGENCY_OFFICIAL_EVENTS", "URGENCY_OFFICIAL_EXAMPLES").forEach { name ->
        val named = providers.environmentVariable(name)
        inputs.property(name, named.orElse(""))
        named.orNull?.takeIf { it.isNotBlank() }?.let { path ->
            inputs.file(path).withPropertyName("$name.file")
            environment(name, path)
        }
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

// Tests tagged "postgres" need Docker and a PostgreSQL image. They run in postgresTest, not in test. The queue and
// the replay have their own tasks below, so each of their classes runs in exactly one task.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres", "queue", "replay") }
    // OfficialPackageContrastTest reads the two files these variables name and is skipped without them. Both the
    // variables and the files are inputs, so exporting them or changing the files runs the task again instead of
    // reusing a result that never contrasted them. Neither is required, and the files are not part of the repository.
    for (variable in listOf("URGENCY_OFFICIAL_EVENTS", "URGENCY_OFFICIAL_EXAMPLES")) {
        val path = officialPath(providers.environmentVariable(variable))
        inputs.property(variable, path.orElse(""))
        inputs.files(path).withPropertyName("$variable.file").withPathSensitivity(PathSensitivity.NONE).optional()
    }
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
}

// The tests that need Docker must not become a requirement of check: leave them out of the coverage run.
extensions.configure<kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension> {
    currentProject {
        instrumentation {
            disabledForTestTasks.add("postgresTest")
        }
    }
}
