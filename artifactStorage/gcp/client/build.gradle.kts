plugins {
    id("buildsrc.convention.kotlin-jvm")
    alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(platform(libs.gcloudBom))
    implementation(libs.gcloudStorage)
    implementation(project(":artifactStorage:api"))
}
