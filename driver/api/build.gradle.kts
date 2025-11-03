plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    api(platform(libs.grpcBom))
    implementation(libs.bundles.kotlinxEcosystem)
    api(libs.temporal)
    api(project(":engine:api"))
    api(project(":artifactStorage:api"))
}