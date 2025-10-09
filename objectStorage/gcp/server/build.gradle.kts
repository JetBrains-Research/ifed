plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(platform(libs.gcloudBom))
    implementation(libs.gcloudStorage)
    implementation(libs.bundles.testcontainers)
    implementation(project(":objectStorage:api"))
    implementation(project(":objectStorage:gcp:init"))
    implementation(project(":objectStorage:gcp:client"))
}
