plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(platform(libs.gcloudBom))
    implementation(libs.gcloudStorage)
    implementation(libs.bundles.testcontainers)
    implementation(project(":artifactStorage:api"))
    api(project(":artifactStorage:gcp:init"))
    implementation(project(":artifactStorage:gcp:client"))
}
