plugins {
    id("com.aether.library")
}

dependencies {
    api(project(":lib:aether-gameplay"))
    compileOnly(libs.paper.api)
    compileOnly(libs.vault.api) {
        exclude(group = "org.bukkit", module = "bukkit")
    }
    compileOnly(libs.placeholderapi) {
        exclude(group = "org.spigotmc", module = "spigot-api")
    }
    compileOnly(libs.luckperms.api)
    compileOnly(libs.bluemap.api)
    compileOnly(libs.craftengine.core)
    compileOnly(libs.craftengine.bukkit)
    compileOnly(libs.skinsrestorer.api)

    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.paper.api)
    testImplementation(libs.caffeine)
    testImplementation(libs.vault.api) {
        exclude(group = "org.bukkit", module = "bukkit")
    }
    testImplementation(libs.placeholderapi) {
        exclude(group = "org.spigotmc", module = "spigot-api")
    }
    testImplementation(libs.luckperms.api)
    testImplementation(libs.bluemap.api)
    testImplementation(libs.craftengine.core)
    testImplementation(libs.craftengine.bukkit)
    testImplementation(libs.skinsrestorer.api)
}
