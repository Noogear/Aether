import io.papermc.paperweight.userdev.ReobfArtifactConfiguration

plugins {
    id("com.aether.library")
    id("io.papermc.paperweight.userdev")
}

// NMS-06: Paper 26.3+ Mojang-Mapped Production only (the single native module in Aether)
paperweight.reobfArtifactConfiguration = ReobfArtifactConfiguration.MOJANG_PRODUCTION
tasks.named("reobfJar") { enabled = false }

dependencies {
    paperweight.paperDevBundle(libs.versions.paper.get())
    api(project(":lib:aether-core"))
    compileOnly(libs.fastutil)
    compileOnly(libs.caffeine)
    compileOnly(libs.craftengine.core)
    compileOnly(libs.craftengine.bukkit)
    compileOnly(libs.skinsrestorer.api)

    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.paper.api)
    testImplementation(libs.fastutil)
    testImplementation(libs.caffeine)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.skinsrestorer.api)
}
