plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherPets")
    bundleProjects.set(listOf(":plugins:pets:api"))
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(libs.fastutil)
    compileOnly(libs.caffeine)
    compileOnly(libs.joml)
    compileOnly(project(":lib:aether-core"))
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))
    compileOnly(project(":plugins:pets:api"))

    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.paper.api)
    testImplementation(libs.fastutil)
    testImplementation(libs.caffeine)
    testImplementation(libs.joml)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.hikaricp)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(project(":lib:aether-core"))
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(project(":plugins:pets:api"))
}
