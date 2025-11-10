plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(project(":driver:api"))
    implementation(project(":aggregator:api"))
    implementation(project(":common:temporal"))

    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testImplementation(libs.kotlinCoroutinesTest)
    testImplementation(libs.temporalTesting)
    testImplementation(libs.mockito)
    testRuntimeOnly(libs.junitPlatformLauncher)
}