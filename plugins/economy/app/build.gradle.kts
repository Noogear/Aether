plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherEconomy")
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(libs.caffeine)
    compileOnly(project(":lib:aether-core"))
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))

    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.paper.api)
    testImplementation(libs.caffeine)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.hikaricp)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(project(":lib:aether-core"))
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
}
