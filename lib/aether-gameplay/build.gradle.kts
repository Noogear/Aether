plugins {
    id("com.aether.library")
}

dependencies {
    api(project(":lib:aether-core"))
    api(project(":lib:aether-engine"))
    compileOnly(libs.paper.api)
    compileOnly(libs.caffeine)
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
    testImplementation(libs.skinsrestorer.api)
    testRuntimeOnly(libs.hikaricp)
    testRuntimeOnly(libs.sqlite.jdbc)
}
