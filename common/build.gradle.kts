plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.bundles.ktorServer)
    implementation(libs.bundles.protobuf)
}

tasks.test {
    useJUnitPlatform()
}