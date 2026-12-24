tasks.register<Zip>("distribution") {
    group = "distribution"
    description = "Packages the Sky runtime, selected platform plugins, and all 6 official Sky addons."
    archiveBaseName.set("AetherSky-V3")
    archiveVersion.set(project(":plugins:sky:app").version.toString())
    destinationDirectory.set(rootProject.layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.FAIL
    from("README.md")
    val modulePaths = listOf(
        ":lib:aether-host",
        ":plugins:economy:app",
        ":plugins:sky:app",
        ":plugins:sky:addons:skyblock",
        ":plugins:sky:addons:growth",
        ":plugins:sky:addons:bank",
        ":plugins:sky:addons:warps",
        ":plugins:sky:addons:biomes",
        ":plugins:sky:addons:decor",
    )
    for (path in modulePaths) {
        val jarTask = project(path).tasks.named<Jar>("jar")
        from(jarTask) {
            into("plugins")
        }
    }
}
