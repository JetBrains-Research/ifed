plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.jacksonBom)
    implementation(libs.bundles.ktorServer)
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(libs.grpcBom)
    implementation(libs.temporal)
    api(project(":common:server"))
}
