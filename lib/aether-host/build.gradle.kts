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
    ))
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(project(":lib:aether-core"))
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))

    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.paper.api)
    testImplementation(project(":lib:aether-core"))
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
}

val runtimeLibraryCoords = listOf(
    "com.github.ben-manes.caffeine:caffeine:${libs.versions.caffeine.get()}",
    "com.zaxxer:HikariCP:${libs.versions.hikaricp.get()}",
    "org.xerial:sqlite-jdbc:${libs.versions.sqlite.get()}",
    "org.mariadb.jdbc:mariadb-java-client:${libs.versions.mariadb.get()}",
    "org.postgresql:postgresql:${libs.versions.postgresql.get()}",
)

tasks.named<ProcessResources>("processResources") {
    inputs.property("runtimeLibraries", runtimeLibraryCoords.joinToString("\n"))
    filesMatching("aether-libraries.txt") {
        expand("runtimeLibraries" to runtimeLibraryCoords.joinToString("\n"))
    }
}
