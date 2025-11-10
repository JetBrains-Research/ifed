plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    api(platform(libs.grpcBom)) // fixing temporal and proto parser grpc version mismatch
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.bundles.ktorServer)
    api(libs.bundles.protobuf)
}