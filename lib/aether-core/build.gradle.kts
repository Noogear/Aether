plugins {
    id("com.aether.library")
    `java-test-fixtures`
}

dependencies {
    api(libs.adventure.key)
    compileOnly(libs.netty.common)
    compileOnly(libs.fastutil)
    compileOnly(libs.snakeyaml)
    compileOnly(libs.caffeine)
    compileOnly(libs.joml)
    compileOnly(libs.hikaricp)
    compileOnly(libs.slf4j.api)

    testFixturesApi(libs.junit.jupiter)

    testImplementation(libs.netty.common)
    testImplementation(libs.fastutil)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.caffeine)
    testImplementation(libs.joml)
    testImplementation(libs.hikaricp)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.slf4j.api)
}
