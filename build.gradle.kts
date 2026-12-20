plugins {
    id("com.aether.guard")
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.21" apply false
    id("com.gradleup.shadow") version "9.4.1" apply false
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
