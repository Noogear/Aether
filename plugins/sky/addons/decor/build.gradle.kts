plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherSky-Decor")
}

dependencies {
    compileOnly(project(":lib:aether-core"))
    compileOnly(libs.paper.api)
    compileOnly(libs.joml)
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))
    compileOnly(project(":plugins:sky:api"))

    testImplementation(project(":lib:aether-core"))
    testImplementation(libs.paper.api)
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(project(":plugins:sky:api"))
}
