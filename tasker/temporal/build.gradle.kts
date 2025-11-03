plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(platform(libs.grpcBom))
    implementation(libs.bundles.ktorServer)
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(project(":common"))
    implementation(project(":tasker:api"))
    implementation(libs.temporal)
    implementation(project(":objectStorage:factory"))
    implementation(project(":tasker:api"))
    implementation(project(":aggregator:engine:api"))
    implementation(project(":objectStorage:api"))

    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testImplementation(libs.kotlinCoroutinesTest)
    testImplementation(libs.bundles.testcontainers)
    testImplementation(project(":temporal:server"))
    testRuntimeOnly(libs.junitPlatformLauncher)
    testImplementation(libs.bundles.ktorClient)
}

