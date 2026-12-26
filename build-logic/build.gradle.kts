plugins {
    `java-gradle-plugin`
}

group = "com.aether.build"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial,-processing,-try,-classfile", "-Werror"))
}

dependencies {
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}

gradlePlugin {
    plugins {
        create("versioning") {
            id = "com.aether.versioning"
            implementationClass = "com.aether.buildlogic.VersioningConvention"
        }
        create("java25") {
            id = "com.aether.java25"
            implementationClass = "com.aether.buildlogic.Java25Convention"
        }
        create("library") {
            id = "com.aether.library"
            implementationClass = "com.aether.buildlogic.LibraryConvention"
        }
        create("plugin") {
            id = "com.aether.plugin"
            implementationClass = "com.aether.buildlogic.PluginConvention"
        }
        create("guard") {
            id = "com.aether.guard"
            implementationClass = "com.aether.buildlogic.GuardConvention"
        }
    }
}
