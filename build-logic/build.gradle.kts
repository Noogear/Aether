plugins {
    `java-gradle-plugin`
}

group = "com.aether.build"
version = "3.0.0-SNAPSHOT"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

gradlePlugin {
    plugins {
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
