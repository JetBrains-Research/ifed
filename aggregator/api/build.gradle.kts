plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.protobuf)
    api(project(":artifactStorage:api"))
    api(libs.temporal)
    api(project(":engine:api"))
}
