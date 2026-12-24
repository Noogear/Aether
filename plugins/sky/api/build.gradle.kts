plugins {
    id("com.aether.library")
}

dependencies {
    compileOnly(project(":lib:aether-core"))
    compileOnly(libs.paper.api)
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))

    testImplementation(project(":lib:aether-core"))
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(libs.paper.api)
}
