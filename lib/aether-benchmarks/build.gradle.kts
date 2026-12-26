plugins {
    id("com.aether.java25")
}

dependencies {
    implementation(project(":lib:aether-core"))
    implementation(testFixtures(project(":lib:aether-core")))
    implementation(project(":lib:aether-engine"))
    implementation(testFixtures(project(":lib:aether-engine")))
    implementation(project(":lib:aether-gameplay"))
    implementation(libs.paper.api)
    implementation(libs.fastutil)
    implementation(libs.caffeine)
    implementation(libs.snakeyaml)
    implementation(libs.netty.buffer)
    implementation(libs.netty.common)
    implementation(libs.netty.transport)
    implementation(libs.slf4j.api)
    implementation(libs.jmh.core)
    implementation(libs.pathetic)
    annotationProcessor(libs.jmh.annprocess)
}

val jmhReportFile = layout.buildDirectory.file("reports/jmh/results.json")

evaluationDependsOn(":lib:aether-engine")

val runJmhBenchmarks by tasks.registering(JavaExec::class) {
    group = "benchmark"
    description = "Executes Aether L4 JMH + -prof gc microbenchmark suite and writes JSON report."
    dependsOn(tasks.named("classes"), ":lib:aether-engine:paperweightUserdevSetup")
    mainClass.set("org.openjdk.jmh.Main")
    classpath = sourceSets.main.get().runtimeClasspath +
        project(":lib:aether-engine").configurations.named("compileClasspath").get()
    doFirst {
        jmhReportFile.get().asFile.parentFile.mkdirs()
    }
    val includePattern = providers.gradleProperty("jmhIncludes").orElse("com.aether.benchmarks..*")
    args(
        includePattern.get(),
        "-rf", "json",
        "-rff", jmhReportFile.get().asFile.absolutePath,
        "-prof", "gc",
        "-foe", "true",
    )
}

// Whole event-loop delivery includes queued tasks and synchronization outside the hot-path budgets.
val compareEventLoopFanOut by tasks.registering(JavaExec::class) {
    group = "benchmark"
    description = "Measures per-viewer and grouped delivery with real Netty event loops."
    dependsOn(tasks.named("classes"), ":lib:aether-engine:paperweightUserdevSetup")
    mustRunAfter(runJmhBenchmarks)
    mainClass.set("org.openjdk.jmh.Main")
    classpath = runJmhBenchmarks.get().classpath
    args("com.aether.engine.protocol.EventLoopFanOutComparison", "-prof", "gc", "-foe", "true")
}

tasks.register<Exec>("verifyJmhBudgets") {
    group = "benchmark"
    description = "Runs JMH benchmarks and enforces BENCH-01/02/03 budgets via check-jmh-budget.mjs."
    dependsOn(runJmhBenchmarks, compareEventLoopFanOut)
    val workspaceRoot = rootProject.projectDir.parentFile
    workingDir = workspaceRoot
    commandLine(
        "node",
        "scripts/guard/check-jmh-budget.mjs",
        "--current", jmhReportFile.get().asFile.absolutePath,
        "--baseline", "governance/benchmarks/baseline.json",
    )
}

tasks.register<JavaExec>("compareFlightPaths") {
    group = "benchmark"
    description = "Compares production navigation and the external candidate on the same bounded obstacle grid."
    dependsOn(tasks.named("classes"))
    mainClass.set("org.openjdk.jmh.Main")
    classpath = sourceSets.main.get().runtimeClasspath
    args("FlightPathBenchmark|PatheticBenchmark", "-prof", "gc", "-foe", "true")
}
