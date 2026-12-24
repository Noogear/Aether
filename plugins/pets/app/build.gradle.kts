plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherPets")
    bundleProjects.set(listOf(":plugins:pets:api"))
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(libs.fastutil)
    compileOnly(libs.caffeine)
    compileOnly(libs.joml)
    compileOnly(project(":lib:aether-core"))
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))
    compileOnly(project(":plugins:pets:api"))

    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.paper.api)
    testImplementation(libs.fastutil)
    testImplementation(libs.caffeine)
    testImplementation(libs.joml)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.hikaricp)
    testImplementation(libs.sqlite.jdbc)
    testRuntimeOnly(libs.mariadb.jdbc)
    testRuntimeOnly(libs.postgresql.jdbc)
    testImplementation(project(":lib:aether-core"))
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(project(":plugins:pets:api"))
}

val jmh by sourceSets.creating {
    java.setSrcDirs(listOf("src/test/jmh"))
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output
}
configurations[jmh.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
dependencies {
    add(jmh.implementationConfigurationName, libs.jmh.core)
    add(jmh.runtimeOnlyConfigurationName, libs.netty.common)
    add(jmh.annotationProcessorConfigurationName, libs.jmh.annprocess)
}
tasks.register<JavaExec>("petsJmh") {
    group = "benchmark"
    classpath = jmh.runtimeClasspath
    mainClass.set("org.openjdk.jmh.Main")
    args("PetsBenchmark", "-prof", "gc", "-foe", "true")
}

tasks.register<JavaExec>("petsReplay") {
    group = "benchmark"
    classpath = jmh.runtimeClasspath
    mainClass.set("com.aether.pets.app.SchedulerReplay")
}

tasks.named("check") {
    dependsOn(tasks.named("compileJmhJava"))
}
