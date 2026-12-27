plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherSky-Growth")
}

dependencies {
    compileOnly(project(":lib:aether-core"))
    compileOnly(libs.paper.api)
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))
    compileOnly(project(":plugins:sky:api"))

    testImplementation(project(":lib:aether-core"))
    testImplementation(libs.paper.api)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.fastutil)
    testImplementation(libs.caffeine)
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(project(":plugins:sky:api"))
    testRuntimeOnly(libs.hikaricp)
    testRuntimeOnly(libs.sqlite.jdbc)
}
