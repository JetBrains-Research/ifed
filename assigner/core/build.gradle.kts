plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(project(":driver:api"))
    implementation(project(":assigner:api"))

    testImplementation(platform(libs.junitBom))
    // Align all io.grpc artifacts for tests using official BOM
    testImplementation(platform(libs.grpcBom))
    testImplementation(libs.junitJupiter)
    testImplementation(libs.kotlinCoroutinesTest)
    testImplementation(libs.temporalTesting)
    testImplementation(libs.mockito)
    testRuntimeOnly(libs.junitPlatformLauncher)
}