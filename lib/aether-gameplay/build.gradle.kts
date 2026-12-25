plugins {
    id("com.aether.library")
}

dependencies {
    api(project(":lib:aether-core"))
    api(project(":lib:aether-engine"))
    compileOnly(libs.paper.api)
    compileOnly(libs.caffeine)
    compileOnly(libs.fastutil)
    compileOnly(libs.concurrentutil)

    testImplementation(testFixtures(project(":lib:aether-core")))
    testImplementation(libs.paper.api)
    testImplementation(libs.caffeine)
    testImplementation(libs.fastutil)
    testImplementation(libs.concurrentutil)
    testRuntimeOnly(libs.hikaricp)
    testRuntimeOnly(libs.sqlite.jdbc)
}
