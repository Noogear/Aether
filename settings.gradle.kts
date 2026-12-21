pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        maven("https://repo.papermc.io/repository/maven-public/")
        mavenCentral()
    }
}

dependencyResolutionManagement {
    // 仓库统一在此托管；由 aether-guard BUILD-05 静态禁止业务子模块私写 repositories {}（兼容 paperweight 内部注册）
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://repo.momirealms.net/releases/")
        maven("https://repo.extendedclip.com/releases/")
        maven("https://repo.bluecolored.de/releases/")
        maven("https://repo.codemc.org/repository/maven-public/")
        maven("https://jitpack.io")
    }
}

rootProject.name = "Aether"

// =========================================================================
// L0 - L3: AetherLib 平台引擎底座（核心维护区）
// =========================================================================
include(
    ":lib:aether-bom",
    ":lib:aether-core",
    ":lib:aether-engine",
    ":lib:aether-gameplay",
    ":lib:aether-host",
    ":lib:aether-benchmarks",
)

// =========================================================================
// L4: 业务薄组装插件（后续按拓扑顺序逐步启用）
// =========================================================================
include(
    ":plugins:economy:app",
)
