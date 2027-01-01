plugins {
    id("com.aether.plugin")
}

aetherPlugin {
    pluginName.set("AetherShop-BuyOrders")
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(project(":lib:aether-engine"))
    compileOnly(project(":lib:aether-gameplay"))
    compileOnly(project(":plugins:shop:api"))

    testImplementation(libs.paper.api)
    testImplementation(project(":lib:aether-engine"))
    testImplementation(project(":lib:aether-gameplay"))
    testImplementation(project(":plugins:shop:api"))
}
