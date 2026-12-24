plugins {
    id("com.aether.library")
}

dependencies {
    compileOnly(project(":lib:aether-core"))

    testImplementation(project(":lib:aether-core"))
}
