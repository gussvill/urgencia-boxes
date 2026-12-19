import info.solidsoft.gradle.pitest.PitestPluginExtension
import info.solidsoft.gradle.pitest.PitestTask
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.Locale
import java.util.concurrent.Executors
import javax.inject.Inject
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.gradle.api.tasks.options.Option
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.process.ExecOperations
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    base
    kotlin("jvm") version "2.4.21" apply false
    id("org.springframework.boot") version "4.2.0" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
    id("info.solidsoft.pitest") version "1.19.0" apply false
}

// QA-001: the time each task of the build took, so that the log of a run shows where its time limit goes. The list
// is printed once, when the build ends, in the order the tasks started; a line printed while tasks run would land
// under the header of the running task.
abstract class TaskTimes : BuildService<BuildServiceParameters.None>, OperationCompletionListener, AutoCloseable {
    private val ended = ConcurrentLinkedQueue<Triple<String, Long, Long>>()

    override fun onFinish(event: FinishEvent) {
        if (event !is TaskFinishEvent) return
        ended.add(Triple(event.descriptor.taskPath, event.result.startTime, event.result.endTime))
    }

    override fun close() {
        if (ended.isEmpty()) return
        val first = ended.minOf { it.second }
        println("task-times: the tasks ran for %.1f s".format(Locale.ROOT, (ended.maxOf { it.third } - first) / 1000.0))
        ended.filter { it.third - it.second >= 1000 }.sortedBy { it.second }.forEach { (path, start, end) ->
            val seconds = listOf(end - start, start - first).map { it / 1000.0 }
            println("task-times: %7.1f s from %6.1f s %s".format(Locale.ROOT, seconds[0], seconds[1], path))
        }
    }
}

/** Where a script tells Gradle what it wants to hear of the tasks of the build. */
abstract class BuildEvents @Inject constructor(val registry: BuildEventsListenerRegistry)

// The console Gradle writes when it has no terminal prints the header of every task: when the task first prints, when
// it ends, or once it has run 30 s without printing. A task that prints after another task printed gets its header
// again, and the measurement reads each suite under exactly one header. So a task prints what it has to say when it
// ends only if it ends within 20 s of its start; the output of a longer one is printed when the build ends, after every
// header. The suites whose evidence is their own output (webCheck, webCoverageVerify, startupTest, securityTest) print
// it always, and the build gives them the conditions for it to be one block: short, or alone.
abstract class TaskOutput : BuildService<BuildServiceParameters.None>, AutoCloseable {
    private val deferred = ConcurrentLinkedQueue<String>()
    private val logger = Logging.getLogger(TaskOutput::class.java)

    fun tell(path: String, startedAt: Long, text: String) {
        if (text.isEmpty()) return
        val seconds = (System.nanoTime() - startedAt) / 1e9
        if (seconds < 20) logger.lifecycle(text) else deferred.add("Output of $path, which ran %.1f s:\n%s".format(seconds, text))
    }

    override fun close() {
        deferred.forEach { logger.lifecycle(it) }
    }
}

val taskOutput = gradle.sharedServices.registerIfAbsent("taskOutput", TaskOutput::class) {}
val printsItsEvidence = setOf("webCheck", "startupTest", "securityTest")

// What a suite that passed prints: the lines that count and time its run, not a line per case or per file. Its cases
// are in its JUnit report, which the measurement reads apart, and the measurement keeps only the last 64 KiB of the log.
// A suite that fails prints all its output.
val passedSummaries = mapOf(
    "webCoverageVerify" to Regex("""^\s*(Test Files|Tests|Duration)\s|^(File|All files)\s+\|"""),
    "componentTest" to Regex("""^\s*(Test Files|Tests|Duration)\s"""),
    "e2eTest" to Regex("""^ℹ (tests|pass|fail|skipped) |^(console journeys|distributed faults|e2eTest): """),
)
val colours = Regex("\u001B\\[[0-9;]*m")

fun summaryOf(task: String, text: String): String {
    val kept = passedSummaries[task] ?: return text
    return text.lineSequence().map { it.replace(colours, "").trimEnd() }.filter { kept.containsMatchIn(it) }.joinToString("\n")
}

objects.newInstance<BuildEvents>().registry.onTaskCompletion(
    gradle.sharedServices.registerIfAbsent("taskTimes", TaskTimes::class) {},
)

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.springframework.boot")
    apply(plugin = "org.jetbrains.kotlinx.kover")
    apply(plugin = "info.solidsoft.pitest")

    group = "dev.urgencia"
    version = "0.1.0"
    extensions.configure<KotlinJvmProjectExtension> {
        jvmToolchain(21)
        // Architecture rules shared by the three services; each module checks them in its architectureTest.
        sourceSets.getByName("test").kotlin.srcDir(rootProject.layout.projectDirectory.dir("qa/architecture/kotlin"))
    }
    dependencyLocking { lockAllConfigurations() }
    dependencies {
        "implementation"(platform("org.springframework.boot:spring-boot-dependencies:4.2.0"))
        "implementation"("org.springframework.boot:spring-boot-starter-webmvc")
        "implementation"("org.springframework.boot:spring-boot-starter-actuator")
        "implementation"("org.springframework.boot:spring-boot-starter-jdbc")
        "implementation"("org.springframework.boot:spring-boot-starter-flyway")
        "runtimeOnly"("org.flywaydb:flyway-database-postgresql")
        "runtimeOnly"("org.postgresql:postgresql")
        "implementation"("org.jetbrains.kotlin:kotlin-reflect")
        "implementation"("tools.jackson.module:jackson-module-kotlin")
        "testImplementation"("org.springframework.boot:spring-boot-starter-test")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
        "testImplementation"("com.tngtech.archunit:archunit-junit6:1.5.1")
    }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        maxParallelForks = 1
        testLogging { events("failed", "skipped") }
        // A test JVM prints two things outside its tests: the warning of class sharing, because an agent is on the boot
        // class path, and the log of Spring Boot closing at exit. Both reach Gradle after the task ends, and with the
        // modules in parallel the console shows them under another running task and repeats its header, while the
        // measurement reads each suite under one header. So neither is printed.
        jvmArgs("-Xshare:off")
        systemProperty("logging.level.org.springframework.boot.tomcat.GracefulShutdown", "WARN")
    }
    // Mutation testing of the classes of the service with its own unit and HTTP tests. Generated members of data
    // classes and the null checks the Kotlin compiler inserts are not behaviour of the product; the entry point is
    // left out as in the coverage report. Thresholds are set by each module.
    extensions.configure<PitestPluginExtension> {
        pitestVersion.set("1.31.0")
        junit5PluginVersion.set("1.2.3")
        targetClasses.set(setOf("dev.urgencia.${project.name}.*"))
        targetTests.set(setOf("dev.urgencia.${project.name}.*"))
        excludedClasses.set(setOf("dev.urgencia.${project.name}.ApplicationKt"))
        excludedTestClasses.set(setOf("dev.urgencia.${project.name}.*ArchitectureTest"))
        excludedMethods.set(setOf("equals", "hashCode", "toString", "component*", "copy", "copy\$default"))
        avoidCallsTo.set(setOf("kotlin.jvm.internal"))
        // The suites that need Docker (a database, a broker) or inspect bytecode kill no mutant faster than the unit
        // tests of the same rule, and a minion would start a container for every mutant.
        excludedGroups.set(setOf("postgres", "recovery", "integration", "architecture"))
        // A rehearsal instance has four CPUs. Each mutated class runs in a fresh, short-lived minion JVM, so the
        // client compiler and the serial collector start it faster than the defaults.
        threads.set(4)
        // The three services run PIT at the same time (pitestServices), so a test may take several times what it took
        // alone. A mutant counts as timed out only past three times its normal time plus ten seconds: a reviewed
        // survivor never becomes TIMED_OUT because the machine is busy, which would leave its review stale.
        timeoutFactor.set(java.math.BigDecimal("3.0"))
        timeoutConstInMillis.set(10_000)
        jvmArgs.set(listOf("-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC"))
        outputFormats.set(setOf("XML"))
        timestampedReports.set(false)
        exportLineCoverage.set(false)
    }
}

// SCN-038: the controlled changes of qa/mutation/controls.json, for the semantic changes of R3, R4, R5 and R7 that PIT
// does not make exactly. For each one, a copy of the named sources with the change applied is compiled over the
// classes of the service, and the tests of its rule run with that copy first on the classpath. Their failures are the
// expected outcome, so the run never fails the build: qa/mutation/gate.py requires them in the reports.
@Suppress("UNCHECKED_CAST")
val controlledChanges = (groovy.json.JsonSlurper().parse(file("qa/mutation/controls.json")) as Map<String, Any>)["controls"]
    as List<Map<String, Any>>
val controlledTests = controlledChanges.map { control ->
    val name = control.getValue("name") as String
    val module = control.getValue("module") as String
    val edits = control.getValue("edits") as List<Map<String, String>>
    val tests = control.getValue("tests") as List<String>
    val service = project(":$module")
    val capital = name.replaceFirstChar { it.uppercase() }
    val sourceSetName = "control$capital"
    val sources = service.layout.projectDirectory.dir("src/main/kotlin/dev/urgencia/$module")
    val copy = service.layout.buildDirectory.dir("qa/controlled/$name/src")
    val prepare = service.tasks.register("prepare${capital}Control") {
        description = "Copy the sources of the controlled change $name with the change applied"
        inputs.file(rootProject.layout.projectDirectory.file("qa/mutation/controls.json"))
        inputs.files(edits.map { sources.file(it.getValue("file")) })
        outputs.dir(copy)
        doLast {
            val directory = copy.get().asFile
            directory.deleteRecursively()
            directory.mkdirs()
            edits.groupBy { it.getValue("file") }.forEach { (source, changes) ->
                var text = sources.file(source).asFile.readText()
                changes.forEach { edit ->
                    val from = edit.getValue("from")
                    check(text.split(from).size == 2) { "$name: '$from' is not found exactly once in $source" }
                    text = text.replace(from, edit.getValue("to"))
                }
                directory.resolve(source).writeText(text)
            }
        }
    }
    val sourceSets = service.extensions.getByType<SourceSetContainer>()
    sourceSets.create(sourceSetName)
    val kotlinProject = service.extensions.getByType<KotlinJvmProjectExtension>()
    kotlinProject.sourceSets.getByName(sourceSetName).kotlin.srcDir(service.files(copy).builtBy(prepare))
    val main = kotlinProject.target.compilations.getByName("main")
    kotlinProject.target.compilations.getByName(sourceSetName).apply {
        // The copy replaces classes of the service, internal ones too, and needs exactly what they need.
        associateWith(main)
        compileDependencyFiles = service.files(main.output.classesDirs, main.compileDependencyFiles)
    }
    service.extensions.configure<KoverProjectExtension> {
        currentProject {
            sources { excludedSourceSets.add(sourceSetName) }
            instrumentation { disabledForTestTasks.add(sourceSetName + "Test") }
        }
    }
    service.tasks.register<Test>(sourceSetName + "Test") {
        group = "verification"
        description = "Run the tests of ${control.getValue("rule")} against the controlled change $name, which they must detect"
        testClassesDirs = sourceSets.getByName("test").output.classesDirs
        classpath = sourceSets.getByName(sourceSetName).output + sourceSets.getByName("test").runtimeClasspath
        filter { tests.forEach { includeTestsMatching(it) } }
        ignoreFailures = true
        // The tests that detect the change fail on purpose, and mutationTest counts them from the results.
        testLogging { events = emptySet() }
        reports.junitXml.outputLocation.set(service.layout.buildDirectory.dir("qa/controlled/$name/results"))
        reports.html.required.set(false)
        outputs.upToDateWhen { false }
    }
}

// With the modules in parallel, the three PIT runs, four minions each, would share the four CPUs of an instance; one
// after another each one keeps them.
project(":assignments").tasks.matching { it.name == "pitest" }.configureEach { mustRunAfter(":app:pitest") }
project(":beds").tasks.matching { it.name == "pitest" }.configureEach { mustRunAfter(":assignments:pitest") }

// What a task prints while it runs reaches the console in pieces, and Gradle prints the header of the task again before
// a piece that follows the output of another task, while the measurement reads each suite under one header. So no task
// prints while it runs, whatever the times of a run:
// - PIT reports its progress for a minute or more. Its output goes to build/reports/pitest/pitest.log of each module and
//   is printed only when PIT fails; mutationTest reads the reports of PIT and summarizes them.
// - A test task gives its skipped tests when it ends (see TaskOutput). It prints a failed test as it happens only
//   because a failed test fails the build. The tasks of the controlled changes print no test: their failures are the
//   outcome they expect, and mutationTest summarizes them too.
// - The compiler of the tests and of the controlled changes, which runs beside other tasks for half a minute and prints
//   its warnings when it ends, prints none: they say nothing about the product.
val controlTasks = controlledTests.map { it.name }.toSet()
subprojects {
    tasks.withType<info.solidsoft.gradle.pitest.PitestTask>().configureEach {
        val output = java.io.ByteArrayOutputStream()
        standardOutput = output
        errorOutput = output
        isIgnoreExitValue = true
        doLast {
            val text = output.toString(Charsets.UTF_8).trimEnd()
            reportDir.get().file("pitest.log").asFile.apply { parentFile.mkdirs() }.writeText(text + "\n")
            val code = executionResult.get().exitValue
            if (code != 0) {
                logger.lifecycle(text)
                throw GradleException("$path: PIT ended with exit code $code")
            }
        }
    }
    tasks.withType<Test>().configureEach {
        val failed = org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED
        testLogging { events = if (name in controlTasks) emptySet() else setOf(failed) }
        val skipped = ConcurrentLinkedQueue<String>()
        addTestListener(object : org.gradle.api.tasks.testing.TestListener {
            override fun afterTest(test: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
                if (result.resultType == org.gradle.api.tasks.testing.TestResult.ResultType.SKIPPED) {
                    skipped.add("${test.className} > ${test.displayName} SKIPPED")
                }
            }
        })
        usesService(taskOutput)
        val service = taskOutput
        var startedAt = 0L
        doFirst { startedAt = System.nanoTime() }
        doLast { service.get().tell(path, startedAt, skipped.joinToString("\n")) }
    }
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        if (name != "compileKotlin") compilerOptions.suppressWarnings.set(true)
    }
}

dependencies {
    kover(project(":app"))
    kover(project(":assignments"))
    kover(project(":beds"))
}

kover {
    reports {
        filters { excludes { classes("dev.urgencia.*.ApplicationKt") } }
        total {
            xml { xmlFile.set(layout.buildDirectory.file("reports/kover/report.xml")) }
            verify {
                rule {
                    minBound(80, CoverageUnit.LINE)
                    minBound(80, CoverageUnit.BRANCH)
                }
            }
        }
    }
}

// The modules build in parallel (gradle.properties). Gradle prints the output of a task in pieces as it arrives, so every
// command of this project keeps its output and gives it in one piece when it ends (see TaskOutput). A command that
// failed prints at once and fails the task.
tasks.withType<Exec>().configureEach {
    val output = java.io.ByteArrayOutputStream()
    standardOutput = output
    errorOutput = output
    isIgnoreExitValue = true
    usesService(taskOutput)
    val service = taskOutput
    var startedAt = 0L
    doFirst { startedAt = System.nanoTime() }
    doLast {
        val text = output.toString(Charsets.UTF_8).trimEnd()
        val code = executionResult.get().exitValue
        when {
            code != 0 -> {
                if (text.isNotEmpty()) logger.lifecycle(text)
                throw GradleException("$path: the command ended with exit code $code")
            }
            name in printsItsEvidence -> if (text.isNotEmpty()) logger.lifecycle(text)
            else -> service.get().tell(path, startedAt, summaryOf(name, text))
        }
    }
}

val webInstall = tasks.register<Exec>("webInstall") {
    workingDir("web")
    commandLine("npm", "ci", "--no-audit", "--no-fund")
    if (gradle.startParameter.isOffline) environment("NPM_CONFIG_OFFLINE", "true")
}
// The coverage run of the console takes longer than Gradle waits before it prints the header of a silent task, beside
// the modules. So it keeps its output, and webCoverageVerify, which only reads it, prints it under its own header in one
// block and fails if the run failed. A run that passed prints its counts and its total coverage (passedSummaries).
abstract class WebCoverage @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Internal
    abstract val web: DirectoryProperty

    @get:Internal
    abstract val record: RegularFileProperty

    @TaskAction
    fun run() {
        val output = java.io.ByteArrayOutputStream()
        val result = exec.exec {
            workingDir(web.get().asFile)
            commandLine("npm", "run", "test:coverage")
            standardOutput = output
            errorOutput = output
            isIgnoreExitValue = true
        }
        val file = record.get().asFile
        file.parentFile.mkdirs()
        file.writeText("${result.exitValue}\n" + output.toString(Charsets.UTF_8).trimEnd())
    }
}
val webCoverageRecord = layout.buildDirectory.file("qa/web-coverage.txt")
val webCoverage = tasks.register<WebCoverage>("webCoverage") {
    description = "Run the tests of the console with their coverage thresholds; webCoverageVerify gives the result"
    dependsOn(webInstall)
    web.set(layout.projectDirectory.dir("web"))
    record.set(webCoverageRecord)
    doNotTrackState("The run is read by webCoverageVerify of the same build")
}
val webCoverageVerify = tasks.register("webCoverageVerify") {
    description = "Print the coverage run of the console and fail if a test or a threshold failed"
    dependsOn(webCoverage)
    val record = webCoverageRecord
    doLast {
        val (code, text) = record.get().asFile.readText().split("\n", limit = 2).let { it[0].toInt() to it.getOrElse(1) { "" } }
        val shown = if (code == 0) summaryOf(name, text) else text
        if (shown.isNotEmpty()) logger.lifecycle(shown)
        if (code != 0) throw GradleException("$path: the coverage run of the console ended with exit code $code")
    }
}
val webCheck = tasks.register<Exec>("webCheck") {
    dependsOn(webCoverageVerify)
    workingDir("web")
    commandLine("sh", "-ec", "npm run lint && npm run typecheck && npm run build")
}

tasks.register<Exec>("componentTest") {
    group = "verification"
    description = "Verify the scenarios of the console against the contract, with the service simulated at the HTTP boundary"
    dependsOn(webInstall)
    workingDir("web")
    commandLine("npm", "run", "test:component")
    outputs.file("build/suite-reports/componentTest.xml")
    // The report proves that the suite ran, so an earlier one never replaces a run.
    outputs.upToDateWhen { false }
}

tasks.register("inputContractTest") {
    dependsOn(":app:test")
}

// The simulator contract cases (SCN-020, SCN-021) run in the Camas unit suite, so that they count for coverage.
tasks.register("bedsContractTest") {
    group = "verification"
    description = "Run the contract cases of the Camas simulator (SCN-020, SCN-021)"
    dependsOn(":beds:test")
}

tasks.register("postgresTest") {
    group = "verification"
    description = "Process events against a real PostgreSQL, also across restarts of the application"
    dependsOn(":app:postgresTest")
}

tasks.register("queueTest") {
    group = "verification"
    description = "Compute the queue, the limits, the rises and the alerts of a live shift"
    dependsOn(":app:queueTest")
}

tasks.register("replayTest") {
    group = "verification"
    description = "Replay an imported day without changing the live shift"
    dependsOn(":app:replayTest")
}

tasks.register("assignmentTest") {
    group = "verification"
    description = "Send each order within its budget, with one key and one holder"
    dependsOn(":assignments:assignmentTest", ":app:assignmentTest")
}

tasks.register("recoveryTest") {
    group = "verification"
    description = "Recover the orders after stops, races and outages, and list the turns of the simulator, over a real PostgreSQL"
    dependsOn(":assignments:recoveryTest", ":app:recoveryTest", ":beds:recoveryTest")
}

tasks.register("integrationTest") {
    group = "verification"
    description = "Deliver events through a real Kafka broker over a real PostgreSQL, with the effects of HTTP"
    dependsOn(":app:integrationTest")
}

tasks.register("acceptanceTest") {
    group = "verification"
    description = "Run the cases CA1 to CA6, R7 and the day of the package in turns of their own"
    dependsOn(":app:acceptanceTest")
}

tasks.register("sessionTest") {
    group = "verification"
    description = "Check that each session keeps its own turns, evidence and keys when it runs the cases"
    dependsOn(":app:sessionTest")
}

abstract class ModuleEvidence : DefaultTask() {
    @get:Input
    abstract val taskName: Property<String>

    @get:Input
    abstract val suiteMap: MapProperty<String, List<String>>

    @get:Internal
    abstract val runDirectory: DirectoryProperty

    @Option(option = "task-id", description = "Select the cumulative verification suite")
    fun select(name: String) {
        val suites = requireNotNull(suiteMap.get()[name]) { "Unsupported work item: $name" }
        taskName.set(name)
        dependsOn(suites)
    }

    @TaskAction
    fun report() {
        val id = taskName.get()
        val suites = suiteMap.get().getValue(id)
        val log = runDirectory.file("$id/verification.log").get().asFile
        log.parentFile.mkdirs()
        log.writeText("workItem=$id\nrequired=" + suites.joinToString(",") + "\n")
    }
}

val moduleEvidence = tasks.register<ModuleEvidence>("moduleEvidence") {
    val base = listOf("check", "koverVerify", "koverXmlReport", "webCheck", "webCoverageVerify")
    val required = mutableMapOf<String, List<String>>()
    fun includeSuites(id: String, inherited: List<String>, vararg suites: String) {
        required[id] = (inherited.flatMap { required.getValue(it) } + base + suites).distinct()
    }
    includeSuites("URG-001", emptyList(), "inputContractTest")
    includeSuites("OPS-001", listOf("URG-001"), "startupTest")
    includeSuites("SEC-001", listOf("OPS-001"), "securityTest")
    includeSuites("URG-002", listOf("SEC-001"), "postgresTest")
    includeSuites("URG-003", listOf("URG-002"), "queueTest", "replayTest")
    includeSuites("URG-004", listOf("SEC-001"), "bedsContractTest")
    includeSuites("URG-005", listOf("URG-003", "URG-004"), "assignmentTest", "recoveryTest")
    includeSuites("MSG-001", listOf("URG-003", "URG-005", "OPS-001"), "integrationTest")
    includeSuites("WEB-001", listOf("URG-003", "SEC-001"), "componentTest", "e2eTest")
    includeSuites("WEB-002", listOf("WEB-001", "URG-005"), "acceptanceTest", "sessionTest")
    includeSuites("QA-001", listOf("URG-005", "SEC-001", "MSG-001"), "architectureTest", "contractTest", "integrationTest", "mutationTest", "newmanTest")
    includeSuites("QA-002", listOf("QA-001", "WEB-002", "MSG-001"), "accessibilityTest", "e2eTest", "integrationTest", "loadTest", "newmanTest", "stressTest")
    includeSuites("OPS-002", listOf("OPS-001", "SEC-001"), "infrastructureTest")
    includeSuites("URG-006", listOf("QA-002", "OPS-002"), "cleanCloneTest", "imageInventoryTest")
    suiteMap.set(required)
    runDirectory.set(layout.projectDirectory.dir("runs"))
    dependsOn(":app:check", ":assignments:check", ":beds:check")
}

// QA-002: suites that bring up their own Compose projects, on a loopback port Docker chooses, run in the background
// from early in the build, beside the module tests and the suites that hold 127.0.0.1:8080. Each one writes its output
// and its reports under build/qa/isolated, and the tasks of its suites wait for it near the end of the build. A run
// still going when the build ends is stopped, and it removes its projects before it exits.
abstract class BackgroundSuites : BuildService<BackgroundSuites.Parameters>, AutoCloseable {
    interface Parameters : BuildServiceParameters {
        val directory: DirectoryProperty
    }

    class Finished(val text: String, val passed: Boolean)

    private val running = java.util.concurrent.ConcurrentHashMap<String, Process>()
    private val finished = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val logger = Logging.getLogger(BackgroundSuites::class.java)

    private fun file(name: String) = parameters.directory.get().file("build/qa/isolated/$name").asFile

    fun start(name: String, vararg command: String) {
        synchronized(running) {
            check(!running.containsKey(name)) { "$name started twice" }
            val log = file("$name.log")
            log.parentFile.mkdirs()
            running[name] = ProcessBuilder(*command)
                .directory(parameters.directory.get().asFile)
                .redirectErrorStream(true)
                .redirectOutput(log)
                .apply { environment()["URGENCY_PREBUILT"] = "true" }
                .start()
        }
    }

    /** Waits for a run and gives its output, and whether it ended well. */
    fun finish(name: String): Finished {
        val process = checkNotNull(running[name]) { "$name did not start" }
        val code = process.waitFor()
        finished.add(name)
        val text = file("$name.log").readText().trimEnd()
        return Finished(if (code == 0) text else "$text\n$name ended with exit code $code", code == 0)
    }

    /**
     * Waits for a run that writes the reports of several suites, leaves the report of one where the build reads it, and
     * gives the summary of that suite without the line of each case that passed, which its report holds. A failure
     * prints the whole summary at once.
     */
    fun report(name: String, suite: String): String {
        // The report of an earlier build never stands for this one, also when this one fails before copying it.
        val target = parameters.directory.get().file("build/suite-reports/$suite.xml").asFile
        target.delete()
        val run = finish(name)
        val source = file("$suite.xml")
        if (!run.passed || !source.isFile) {
            logger.lifecycle(run.text)
            throw GradleException("$suite: the run $name ended without its report")
        }
        target.parentFile.mkdirs()
        source.copyTo(target, overwrite = true)
        val summary = file("$suite.txt")
        val text = if (summary.isFile) summary.readText().trimEnd() else run.text
        if (Regex("<(failure|error)\\b").containsMatchIn(source.readText())) {
            logger.lifecycle(text)
            throw GradleException("$suite: some cases failed, see build/suite-reports/$suite.xml")
        }
        return text.lineSequence().filterNot { it.startsWith("PASSED ") }.joinToString("\n")
    }

    /**
     * Stops the runs still going when the build ends, which remove their stacks first: a run waits at most 120 s for
     * Compose to remove each stack (qa/isolated/stack.py), and the build waits 180 s for it. A run whose suites never
     * read it, because the build failed before, prints its output here, so that failure does not hide this one.
     */
    override fun close() {
        running.values.filter { it.isAlive }.forEach { it.destroy() }
        running.values.forEach { if (!it.waitFor(180, java.util.concurrent.TimeUnit.SECONDS)) it.destroyForcibly() }
        running.keys.filter { it !in finished }.sorted().forEach { name ->
            val log = file("$name.log")
            val text = if (log.isFile) log.readText().trimEnd() else ""
            logger.lifecycle("Background run $name, not read by any suite (exit code ${running.getValue(name).exitValue()}):\n$text")
        }
    }
}

abstract class Commands @Inject constructor(val exec: ExecOperations)

val backgroundSuites = gradle.sharedServices.registerIfAbsent("backgroundSuites", BackgroundSuites::class) {
    parameters.directory.set(layout.projectDirectory)
}

val startSharedStack = tasks.register("startSharedStack") {
    description = "Start in the background the stack shared by accessibilityTest, loadTest and stressTest"
    dependsOn(":app:bootJar", ":assignments:bootJar", ":beds:bootJar", webCheck)
    usesService(backgroundSuites)
    doNotTrackState("It starts a live stack")
    val background = backgroundSuites
    doLast { background.get().start("shared", "python3", "-B", "qa/isolated/shared.py") }
}

val startDistributedFaults = tasks.register("startDistributedFaults") {
    description = "Start in the background the journeys of e2eTest that restart and cut the services of their own stacks"
    dependsOn(":app:bootJar", ":assignments:bootJar", ":beds:bootJar", webCheck)
    usesService(backgroundSuites)
    doNotTrackState("It starts live stacks")
    val background = backgroundSuites
    doLast { background.get().start("distributed", "python3", "-B", "qa/isolated/distributed.py") }
}

tasks.register("accessibilityTest") {
    group = "verification"
    description = "Run axe-core in the browser on the empty and active queue, an error, the alerts and the recovery, on " +
        "desktop and mobile, with a negative control, over the shared stack"
    dependsOn(startSharedStack)
    // It waits for the shared stack, so it goes after the suites that hold the root project and 127.0.0.1:8080, and
    // before e2eTest, which waits for the distributed faults, the longest of the background runs.
    mustRunAfter("newmanTest", "contractTest")
    usesService(backgroundSuites)
    usesService(taskOutput)
    outputs.file("build/suite-reports/accessibilityTest.xml")
    outputs.upToDateWhen { false }
    val background = backgroundSuites
    val service = taskOutput
    doLast {
        val startedAt = System.nanoTime()
        service.get().tell(path, startedAt, background.get().report("shared", "accessibilityTest"))
    }
}

tasks.register("loadTest") {
    group = "verification"
    description = "Read the queues of two isolated fictitious shifts with ten k6 readers and hold the thresholds, over the " +
        "shared stack"
    dependsOn(startSharedStack)
    mustRunAfter("newmanTest", "contractTest", "accessibilityTest")
    usesService(backgroundSuites)
    usesService(taskOutput)
    outputs.file("build/suite-reports/loadTest.xml")
    outputs.upToDateWhen { false }
    val background = backgroundSuites
    val service = taskOutput
    doLast {
        val startedAt = System.nanoTime()
        service.get().tell(path, startedAt, background.get().report("shared", "loadTest"))
    }
}

tasks.register("stressTest") {
    group = "verification"
    description = "Raise the k6 readers to 10, 20 and 30 within the quotas, write meanwhile, and recover the thresholds " +
        "with ten readers, over the shared stack"
    dependsOn(startSharedStack)
    mustRunAfter("newmanTest", "contractTest", "loadTest")
    usesService(backgroundSuites)
    usesService(taskOutput)
    outputs.file("build/suite-reports/stressTest.xml")
    outputs.upToDateWhen { false }
    val background = backgroundSuites
    val service = taskOutput
    doLast {
        val startedAt = System.nanoTime()
        service.get().tell(path, startedAt, background.get().report("shared", "stressTest"))
    }
}

tasks.register<Exec>("startupTest") {
    group = "verification"
    description = "Exercise two starts and the isolated service profiles with Docker Compose"
    dependsOn(":app:bootJar", ":assignments:bootJar", ":beds:bootJar", webCheck, "inputContractTest")
    environment("URGENCY_PREBUILT", "true")
    commandLine("python3", "-B", "qa/tests/startup.py")
    // Live containers and persisted rows are not reproducible task outputs.
    doNotTrackState("A live Compose startup must run every time")
}

tasks.register<Exec>("securityTest") {
    group = "verification"
    description = "Verify session ownership, CSRF, quotas and service credentials on the Compose stack"
    dependsOn(":app:test", ":assignments:test", ":beds:test")
    dependsOn(":app:bootJar", ":assignments:bootJar", ":beds:bootJar", webCheck)
    // Both suites publish 127.0.0.1:8080.
    mustRunAfter("startupTest")
    environment("URGENCY_PREBUILT", "true")
    commandLine("python3", "-B", "qa/tests/security.py")
    doNotTrackState("Live sessions, rows and containers are created on every run")
}

tasks.register("e2eTest") {
    group = "verification"
    description = "Operate the console in a real browser over the whole product, started with Docker Compose, and add the " +
        "distributed faults that ran in the background on their own stacks"
    dependsOn(":app:bootJar", ":assignments:bootJar", ":beds:bootJar", webCheck, startDistributedFaults)
    // Every suite that starts the product publishes 127.0.0.1:8080. This one goes last of them and of the suites of the
    // shared stack, so the faults started early in the background have the most time to end before it waits for them.
    mustRunAfter("startupTest", "securityTest", "newmanTest", "contractTest", "stressTest")
    // It also goes after PIT, whose four minions would take the CPUs of the browser while its waits run.
    mustRunAfter(":app:pitest", ":assignments:pitest", ":beds:pitest")
    usesService(backgroundSuites)
    usesService(taskOutput)
    outputs.file("build/suite-reports/e2eTest.xml")
    // Live containers and a browser are not reproducible inputs, so an earlier report never replaces a run.
    outputs.upToDateWhen { false }
    val background = backgroundSuites
    val service = taskOutput
    val run = objects.newInstance<Commands>()
    val reports = listOf("build/suite-reports/e2eTest.xml", "build/qa/isolated/console.xml").map { file(it) }
    doLast {
        val startedAt = System.nanoTime()
        // The reports of an earlier build never stand for this one.
        reports.forEach { it.delete() }
        val output = java.io.ByteArrayOutputStream()
        val console = run.exec.exec {
            environment("URGENCY_PREBUILT", "true")
            commandLine(
                "node", "--test",
                "--test-reporter=spec", "--test-reporter-destination=stdout",
                "--test-reporter=junit", "--test-reporter-destination=build/qa/isolated/console.xml",
                "qa/e2e/console.test.mjs",
            )
            standardOutput = output
            errorOutput = output
            isIgnoreExitValue = true
        }
        val faults = background.get().finish("distributed")
        val merged = java.io.ByteArrayOutputStream()
        val merge = run.exec.exec {
            commandLine(
                "python3", "-B", "qa/isolated/report.py", "merge", "build/suite-reports/e2eTest.xml",
                "build/qa/isolated/console.xml", "build/qa/isolated/distributed.xml",
            )
            standardOutput = merged
            errorOutput = merged
            isIgnoreExitValue = true
        }
        val text = listOf(
            output.toString(Charsets.UTF_8).trimEnd(),
            "console journeys: node ended with exit code ${console.exitValue}",
            faults.text,
            merged.toString(Charsets.UTF_8).trimEnd(),
        ).joinToString("\n")
        val failed = listOfNotNull(
            "the console journeys".takeIf { console.exitValue != 0 },
            "the distributed faults".takeIf { !faults.passed },
            "the merged report".takeIf { merge.exitValue != 0 },
        )
        if (failed.isNotEmpty()) {
            logger.lifecycle(text)
            throw GradleException("e2eTest failed in " + failed.joinToString(", "))
        }
        service.get().tell(path, startedAt, summaryOf(name, text))
    }
}

tasks.register<Exec>("infrastructureTest") {
    group = "verification"
    description = "Validate the cloud definition offline and rehearse its machine without deploying"
    dependsOn(":app:bootJar", ":assignments:bootJar", ":beds:bootJar", webCheck)
    // The live suites use the same :local tags and the same port, so they never run at the same time.
    mustRunAfter("startupTest", "securityTest")
    commandLine("python3", "-B", "qa/tests/infrastructure.py")
    // The rehearsal starts containers, which are not reproducible task outputs.
    doNotTrackState("A live rehearsal must run every time")
}

// QA-001: architecture rules of the three services, run by their own Test tasks (tag architecture).
tasks.register("architectureTest") {
    group = "verification"
    description = "Check the dependency rules of the three services and their negative cases"
    dependsOn(":app:architectureTest", ":assignments:architectureTest", ":beds:architectureTest")
}

/** One run of PIT as its pitest task would start it. Its output is kept until the three runs have ended. */
class PitRun(
    val path: String,
    private val record: File,
    private val main: String,
    private val classes: List<File>,
    private val words: List<String>,
    private val options: List<String>,
    private val java: String,
    private val directory: File,
    private val variables: Map<String, Any>,
) {
    val output = ByteArrayOutputStream()

    /** Runs it to the end and returns the seconds it took. */
    fun start(exec: ExecOperations): Long {
        val begun = System.nanoTime()
        exec.javaexec {
            mainClass.set(main)
            classpath(classes)
            args(words)
            jvmArgs(options)
            executable = java
            workingDir = directory
            environment(variables)
            standardOutput = output
            errorOutput = output
        }
        return (System.nanoTime() - begun) / 1_000_000_000
    }

    /** Writes the whole output to its record and returns the statistics PIT prints at its end. */
    fun keep(): List<String> {
        val text = output.toString(Charsets.UTF_8)
        record.parentFile.mkdirs()
        record.writeText(text)
        return text.lines().dropWhile { it != "- Statistics" }.drop(2).takeWhile { it.startsWith(">>") }
    }

    /** The whole output, for a run that failed. */
    fun whole(): String = output.toString(Charsets.UTF_8)
}

/** What a task of this script needs to start other programs while it runs. */
interface ProgramLauncher {
    @get:Inject
    val exec: ExecOperations
}

// QA-001: PIT of the three services at the same time. Each run is the one its own pitest task would start: the same
// arguments, built by the plugin from the pitest block of the service, the same launcher, classpath and JVM. The plugin
// only builds them in its private argumentsForPit, which is read here; a version of the plugin without it fails the
// build. A run of PIT waits mostly for its slowest class, so three of them at once take about as long as the slowest
// one. The whole output of each run goes to pit.log in the report directory of its service. When the three have ended,
// the log of the build shows the statistics of each one, or the whole output of a run that failed: the log a
// measurement keeps is only its last 64 KiB, and the tables of each mutator would push the first tasks out of it.
val servicePits = listOf("app", "assignments", "beds").map { project(":$it").tasks.named<PitestTask>("pitest") }
val pitestServices = tasks.register("pitestServices") {
    group = "verification"
    description = "Run PIT on the three services at the same time, each as its pitest task would"
    // What each pitest task needs before it runs, without the pitest tasks themselves.
    dependsOn(provider { servicePits.map { it.get().taskDependencies } })
    val launcher = objects.newInstance<ProgramLauncher>()
    doNotTrackState("The reports are judged by mutationTest, which always runs again")
    doLast {
        val arguments = PitestTask::class.java.getDeclaredMethod("argumentsForPit").apply { isAccessible = true }
        // Everything is read from the pitest tasks on this thread, which holds the locks of their projects.
        val runs = servicePits.map { it.get() }.map { pit ->
            PitRun(
                pit.path, pit.reportDir.get().file("pit.log").asFile,
                pit.mainClass.get(), pit.launchClasspath.files.toList(),
                (arguments.invoke(pit) as List<*>).map { it.toString() },
                pit.mainProcessJvmArgs.orNull?.takeIf { it.isNotEmpty() } ?: pit.jvmArgs.orEmpty(),
                pit.javaLauncher.get().executablePath.asFile.absolutePath, pit.workingDir, pit.environment.toMap(),
            )
        }
        val pool = Executors.newFixedThreadPool(runs.size)
        val ended = try {
            runs.map { run -> pool.submit<Long> { run.start(launcher.exec) } }.map { runCatching { it.get() } }
        } finally {
            pool.shutdown()
        }
        runs.zip(ended).forEach { (run, seconds) ->
            val statistics = run.keep()
            val failure = seconds.exceptionOrNull()
            if (failure == null) {
                println("> PIT ${run.path}: ended in ${seconds.getOrThrow()} s, all its output in build/reports/pitest")
                statistics.forEach(::println)
            } else {
                println("> PIT ${run.path}: failed: ${failure.cause?.message ?: failure.message}")
                print(run.whole())
            }
        }
        ended.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw GradleException("PIT failed", it.cause ?: it) }
    }
}

// QA-001: PIT on the three services, then the gate that accepts only detected or reviewed mutants.
tasks.register<Exec>("mutationTest") {
    group = "verification"
    description = "Run PIT on the rules and boundaries of the three services and the controlled changes, and gate the " +
        "undetected mutants against qa/mutation/reviewed.tsv"
    dependsOn(pitestServices, controlledTests)
    inputs.file("qa/mutation/reviewed.tsv")
    inputs.file("qa/mutation/controls.json")
    inputs.file("qa/mutation/gate.py")
    // The reports that the gate judges: the PIT report of each service and the results of each controlled change.
    inputs.files(listOf("app", "assignments", "beds").map { "$it/build/reports/pitest/mutations.xml" }).withPropertyName("pitReports")
    inputs.files(controlledChanges.map { "${it.getValue("module")}/build/qa/controlled/${it.getValue("name")}/results" })
        .withPropertyName("controlledResults")
    outputs.file("build/suite-reports/mutationTest.xml")
    commandLine("python3", "-B", "-u", "qa/mutation/gate.py")
    // The gate reads reports written by other tasks: an earlier verdict never stands in for this one.
    doNotTrackState("It judges the reports of the last PIT and controlled runs")
}

// QA-001: Postman collections with Newman against the services of this build on a disposable Compose stack.
tasks.register<Exec>("newmanTest") {
    group = "verification"
    description = "Run the Postman collections with Newman against a disposable Compose stack"
    dependsOn(":app:bootJar", ":assignments:bootJar", ":beds:bootJar", webCheck)
    // The stack publishes 127.0.0.1:8080, like the other Compose suites.
    mustRunAfter("startupTest", "securityTest")
    environment("URGENCY_PREBUILT", "true")
    outputs.file("build/suite-reports/newmanTest.xml")
    outputs.file("build/qa/newman/exchanges.json")
    commandLine("python3", "-B", "-u", "qa/newman/suite.py")
    doNotTrackState("Live sessions, rows and containers are created on every run")
}

// QA-001: the OpenAPI documents of contracts/ and the responses that newmanTest observed.
tasks.register<Exec>("contractTest") {
    group = "verification"
    description = "Validate the OpenAPI documents and check the responses observed by newmanTest against them"
    dependsOn("newmanTest")
    environment("NODE_PATH", System.getenv("QA_NODE_MODULES") ?: "/opt/qa/node_modules")
    outputs.file("build/suite-reports/contractTest.xml")
    commandLine("node", "qa/contracts/verify.cjs")
    doNotTrackState("It reads the exchanges of the last newmanTest run")
}

// startupTest and securityTest are read by the measurement from their own output, which their Python suites give when
// they end, after minutes. Gradle prints the header of each one once it has run 30 s without printing, and again before
// that output if another task printed meanwhile (see TaskOutput). So each one runs alone: everything they need, and the
// start of the stacks in the background, runs before startupTest, and every other task waits for securityTest. The
// background runs print nothing until their suites read them. The tasks that go before are worked out when Gradle
// schedules the build.
val beforeTheSuitesAlone: Set<Task> by lazy {
    val found = mutableSetOf<Task>(startSharedStack.get(), startDistributedFaults.get())
    fun needs(task: Task) {
        task.taskDependencies.getDependencies(task).forEach { if (found.add(it)) needs(it) }
    }
    (listOf(tasks.getByName("startupTest"), tasks.getByName("securityTest")) + found.toList()).forEach(::needs)
    found
}
tasks.named("startupTest") { mustRunAfter(java.util.concurrent.Callable { beforeTheSuitesAlone }) }
allprojects {
    tasks.configureEach {
        val task = this
        if (path != ":startupTest" && path != ":securityTest" && name != "clean") {
            mustRunAfter(java.util.concurrent.Callable { if (task in beforeTheSuitesAlone) emptyList() else listOf(":securityTest") })
        }
    }
}
