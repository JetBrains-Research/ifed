plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(project(":driver:api"))
    implementation(project(":assigner:api"))
    //implementation(project(":aggregator:api"))
}