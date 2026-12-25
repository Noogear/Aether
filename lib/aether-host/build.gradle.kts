plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherLib")
    requireAetherLib.set(false)
    bundleProjects.set(listOf(
        ":lib:aether-core",
        ":lib:aether-engine",
        ":lib:aether-gameplay",
        ":lib:aether-compat",
    ))
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(project(":lib:aether-core"))
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))
    compileOnly(project(":lib:aether-compat"))

    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.paper.api)
    testImplementation(project(":lib:aether-core"))
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(project(":lib:aether-compat"))
}

val runtimeLibraryCoords = listOf(
    libs.caffeine.get().toString(),
    libs.hikaricp.get().toString(),
    libs.sqlite.jdbc.get().toString(),
    libs.mariadb.jdbc.get().toString(),
    libs.postgresql.jdbc.get().toString(),
)

tasks.named<ProcessResources>("processResources") {
    inputs.property("runtimeLibraries", runtimeLibraryCoords.joinToString("\n"))
    filesMatching("aether-libraries.txt") {
        expand("runtimeLibraries" to runtimeLibraryCoords.joinToString("\n"))
    }
}
