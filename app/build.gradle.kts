dependencies {
    testImplementation("org.yaml:snakeyaml")
}
tasks.withType<Test>().configureEach {
    val contracts = rootProject.layout.projectDirectory.dir("contracts")
    inputs.dir(contracts)
    systemProperty("publicContracts", contracts.asFile.absolutePath)
}
