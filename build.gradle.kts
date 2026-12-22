plugins {
    id("com.aether.versioning")
    id("com.aether.guard")
    alias(libs.plugins.paperweight.userdev) apply false
    alias(libs.plugins.shadow) apply false
}

tasks.register("verifyAll") {
    group = "verification"
    description = "Runs Aether V3 strict architecture/performance guard + build-logic & all subproject checks."
    dependsOn("verifyAetherConstitution")
    dependsOn(gradle.includedBuild("build-logic").task(":check"))
    dependsOn(subprojects
        .filter { it.childProjects.isEmpty() && it.name != "aether-bom" }
        .map { "${it.path}:check" })
}
