plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherSky")
    bundleProjects.set(listOf(":plugins:sky:api", ":plugins:sky:domain"))
}

dependencies {
    compileOnly(project(":lib:aether-core"))
    compileOnly(libs.paper.api)
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))
    compileOnly(project(":plugins:sky:api"))
    compileOnly(project(":plugins:sky:domain"))
    compileOnly(libs.fastutil)
    compileOnly(libs.caffeine)

    testImplementation(project(":lib:aether-core"))
    testImplementation(libs.paper.api)
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(project(":plugins:sky:api"))
    testImplementation(project(":plugins:sky:domain"))
    listOf("bank", "biomes", "decor", "growth", "skyblock", "warps").forEach {
        testImplementation(project(":plugins:sky:addons:$it"))
    }
    testImplementation(libs.fastutil)
    testImplementation(libs.caffeine)
    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.snakeyaml)
    testImplementation(libs.hikaricp)
    testImplementation(libs.sqlite.jdbc)
}
