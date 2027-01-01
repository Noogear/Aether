pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        maven("https://repo.papermc.io/repository/maven-public/")
        mavenCentral()
    }
}

dependencyResolutionManagement {
    // 仓库统一由 build-logic/AetherRepositories.java 单点注册（兼容 paperweight 内部注册），并由 aether-guard BUILD-05 禁止业务子模块私写 repositories {}
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
}

rootProject.name = "Aether"

// =========================================================================
// L0 - L4: AetherLib 平台引擎底座（核心维护区）
// =========================================================================
include(
    ":lib:aether-bom",
    ":lib:aether-core",
    ":lib:aether-engine",
    ":lib:aether-gameplay",
    ":lib:aether-compat",
    ":lib:aether-host",
    ":lib:aether-benchmarks",
)

// =========================================================================
// L5: 业务薄组装插件（按需绿地重写接入）
// =========================================================================
include(
    ":plugins:economy:app",
    ":plugins:shop:api",
    ":plugins:shop:domain",
    ":plugins:shop:app",
    ":plugins:shop:addons:auction",
    ":plugins:shop:addons:buyorders",
    ":plugins:shop:addons:playershop",
    ":plugins:pets:api",
    ":plugins:pets:app",
    ":plugins:sky:api",
    ":plugins:sky:domain",
    ":plugins:sky:app",
    ":plugins:sky:addons:skyblock",
    ":plugins:sky:addons:oneblock",
    ":plugins:sky:addons:growth",
    ":plugins:sky:addons:bank",
    ":plugins:sky:addons:warps",
    ":plugins:sky:addons:biomes",
    ":plugins:sky:addons:decor",
)
