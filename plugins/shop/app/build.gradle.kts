plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherShop")
    bundleProjects.set(listOf(":plugins:shop:api", ":plugins:shop:domain"))
}

dependencies {
    compileOnly(project(":lib:aether-core"))
    compileOnly(libs.paper.api)
    compileOnly(libs.fastutil)
    compileOnly(project(":plugins:sky:api"))
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))
    compileOnly(project(":plugins:shop:api"))
    compileOnly(project(":plugins:shop:domain"))

    testImplementation(project(":lib:aether-core"))
    testImplementation(libs.paper.api)
    testImplementation(libs.fastutil)
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(project(":plugins:shop:api"))
    testImplementation(project(":plugins:shop:domain"))
    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(testFixtures(project(":plugins:economy:app")))
    testImplementation(libs.snakeyaml)
    testImplementation(libs.hikaricp)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.jmh.core)
    testAnnotationProcessor(libs.jmh.annprocess)
}

// Keep business fixtures out of the platform benchmark classpath and plugin artifact.
tasks.register<JavaExec>("benchmarkShop") {
    group = "benchmark"
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("org.openjdk.jmh.Main")
    val report = layout.buildDirectory.file("reports/jmh/shop.json")
    doFirst { report.get().asFile.parentFile.mkdirs() }
    args("com.aether.shop.app.ShopBenchmark.*", "-prof", "gc", "-foe", "true",
        "-rf", "json", "-rff", report.get().asFile.absolutePath)
}
