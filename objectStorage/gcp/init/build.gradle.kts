plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(platform(libs.gcloudBom))
    implementation(libs.gcloudStorage)
}