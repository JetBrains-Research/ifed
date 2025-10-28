plugins {
    id("buildsrc.convention.kotlin-jvm")
    alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    api("com.fasterxml.jackson.core:jackson-annotations:3.0-rc5")
}
