plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(project(":aggregator:engine:api"))
    implementation(project(":common"))
}