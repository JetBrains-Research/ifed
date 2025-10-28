plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(project(":aggregator:api"))
    implementation(project(":engine:json"))
    implementation(project(":engine:tff"))
    implementation(project(":artifactStorage:factory"))
    implementation(project(":common"))

    testImplementation(project(":artifactStorage:gcp:server"))
    testImplementation(platform(libs.junitBom))
    testImplementation(platform(libs.gcloudBom))
    testImplementation(libs.gcloudStorage)
    testImplementation(libs.junitJupiter)
    testImplementation(libs.kotlinCoroutinesTest)
    testRuntimeOnly(libs.junitPlatformLauncher)
}