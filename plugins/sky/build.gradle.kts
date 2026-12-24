tasks.register<Zip>("distribution") {
    group = "distribution"
    description = "Packages the Sky runtime, selected platform plugins, and all official Sky addons."
    archiveBaseName.set("AetherSky-V3")
    archiveVersion.set(project(":plugins:sky:app").version.toString())
    destinationDirectory.set(rootProject.layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.FAIL
    from("README.md")
    val runtime = listOf(project(":lib:aether-host"), project(":plugins:economy:app"), project(":plugins:sky:app"))
    for (module in runtime + project(":plugins:sky:addons").childProjects.values) {
        val artifact = module.tasks.named<Jar>("jar")
        from(artifact) {
            into("plugins")
            rename { artifact.get().archiveBaseName.get() + ".jar" }
        }
    }
}
