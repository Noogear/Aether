plugins {
    id("com.aether.guard")
    alias(libs.plugins.paperweight.userdev) apply false
    alias(libs.plugins.shadow) apply false
}

allprojects {
    group = rootProject.property("group").toString()
    version = rootProject.property("version").toString()
}

tasks.register("verifyAll") {
    group = "verification"
    description = "Runs Aether V3 strict architecture/performance guard + all subproject checks."
    dependsOn("verifyAetherConstitution")
    dependsOn(subprojects
        .filter { it.childProjects.isEmpty() && it.name != "aether-bom" }
        .map { "${it.path}:check" })
}
