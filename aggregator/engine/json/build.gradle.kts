plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinPluginSerialization)
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(project(":aggregator:engine:api"))
    implementation(project(":common"))
}

kotlin {
    jvmToolchain(17)
}