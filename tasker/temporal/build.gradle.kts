plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.ktorServer)
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(project(":common"))
    implementation(project(":tasker:api"))
    implementation("io.temporal:temporal-sdk:1.22.3")
    implementation(project(":objectStorage:factory"))
    implementation(project(":tasker:api"))

    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testImplementation(libs.kotlinCoroutinesTest)
    testImplementation(libs.bundles.testcontainers)
    testImplementation(project(":workflow:temporal:server"))
    testRuntimeOnly(libs.junitPlatformLauncher)
    testImplementation(libs.bundles.ktorClient)
}

