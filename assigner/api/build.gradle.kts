plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    api(libs.temporal)
    //api(project(":engine:api"))
    api(project(":artifactStorage:api"))
}