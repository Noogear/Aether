import io.papermc.paperweight.userdev.ReobfArtifactConfiguration

plugins {
    id("com.aether.library")
    `java-test-fixtures`
    id("io.papermc.paperweight.userdev")
}

// NMS-06: Paper 26.3+ Mojang-Mapped Production only (the single native module in Aether)
paperweight.reobfArtifactConfiguration = ReobfArtifactConfiguration.MOJANG_PRODUCTION
tasks.named("reobfJar") { enabled = false }

sourceSets.testFixtures {
    compileClasspath += sourceSets.main.get().compileClasspath
}

dependencies {
    paperweight.paperDevBundle(libs.versions.paper.get())
    api(project(":lib:aether-core"))
    compileOnly(libs.fastutil)
    compileOnly(libs.caffeine)

    testFixturesImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.paper.api)
    testImplementation(libs.fastutil)
    testImplementation(libs.caffeine)
    testImplementation(libs.snakeyaml)
}
