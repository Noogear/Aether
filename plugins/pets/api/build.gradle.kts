plugins {
    id("com.aether.library")
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(project(":lib:aether-core"))
}
