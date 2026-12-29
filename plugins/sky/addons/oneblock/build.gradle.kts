plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherSky-OneBlock")
}

dependencies {
    compileOnly(project(":lib:aether-core"))
    compileOnly(libs.paper.api)
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))
    compileOnly(project(":plugins:sky:api"))

    testImplementation(project(":lib:aether-core"))
    testImplementation(libs.paper.api)
    testRuntimeOnly(libs.caffeine)
    testRuntimeOnly(libs.hikaricp)
    testRuntimeOnly(libs.sqlite.jdbc)
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(project(":plugins:sky:api"))
}
