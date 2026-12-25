plugins {
    `java-platform`
    `maven-publish`
}

dependencies {
    constraints {
        rootProject.subprojects
            .filter { it.path.startsWith(":lib:") && it != project && it.name != "aether-host" && it.name != "aether-benchmarks" }
            .forEach { sub ->
                api("${sub.group}:${sub.name}:${sub.version}")
            }
        api(libs.paper.api)
        api(libs.fastutil)
        api(libs.netty.common)
        api(libs.netty.buffer)
        api(libs.caffeine)
        api(libs.hikaricp)
        api(libs.snakeyaml)
        api(libs.joml)
        api(libs.adventure.key)
        api(libs.slf4j.api)
        api(libs.jspecify)
        api(libs.jetbrains.annotations)
    }
}

publishing {
    publications {
        create<MavenPublication>("mavenBom") {
            from(components["javaPlatform"])
        }
    }
    repositories {
        mavenLocal()
    }
}
