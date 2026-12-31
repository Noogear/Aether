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

// Only the build tool reads Paper's generated constants. Online decoding uses the live registry.
val registryIndex by sourceSets.creating
dependencies {
    add(registryIndex.compileOnlyConfigurationName, libs.jspecify)
    add(registryIndex.runtimeOnlyConfigurationName, libs.paper.api)
}
configurations.named(registryIndex.runtimeClasspathConfigurationName) { isTransitive = false }
val generatedKeys = layout.buildDirectory.dir("generated/sources/paperKeys")
val generatePaperKeys by tasks.registering(JavaExec::class) {
    classpath = registryIndex.runtimeClasspath
    mainClass.set("com.aether.codegen.PaperKeys")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    outputs.dir(generatedKeys)
    args(generatedKeys.get().asFile.absolutePath)
}
sourceSets.main {
    java.srcDir(generatePaperKeys)
}
