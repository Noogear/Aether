plugins {
    id("com.aether.library")
    `java-test-fixtures`
}

dependencies {
    compileOnly(libs.netty.common)
    compileOnly(libs.fastutil)
    compileOnly(libs.snakeyaml)
    compileOnly(libs.caffeine)
    compileOnly(libs.hikaricp)

    testFixturesApi(libs.junit.jupiter)
    testFixturesCompileOnly(libs.jspecify)

    testImplementation(libs.netty.common)
    testImplementation(libs.fastutil)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.caffeine)
    testImplementation(libs.hikaricp)
    testImplementation(libs.sqlite.jdbc)
}
