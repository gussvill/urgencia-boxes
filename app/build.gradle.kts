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
}
