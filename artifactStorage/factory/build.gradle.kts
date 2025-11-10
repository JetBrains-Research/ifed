plugins {
    id("buildsrc.convention.kotlin-jvm")
    alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    api(project(":artifactStorage:api"))
    implementation(project(":artifactStorage:gcp:client"))

    testImplementation(project(":artifactStorage:gcp:server"))
    testImplementation(platform(libs.junitBom))
    testImplementation(platform(libs.gcloudBom))
    testImplementation(libs.gcloudStorage)
    testImplementation(libs.junitJupiter)
    testImplementation(libs.bundles.testcontainers)
    testImplementation(libs.kotlinCoroutinesTest)
    testRuntimeOnly(libs.junitPlatformLauncher)
}

tasks.test {
    systemProperty("projectDir", rootProject.projectDir.absolutePath)
    useJUnitPlatform()
}
