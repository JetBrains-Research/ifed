plugins {
    id("buildsrc.convention.kotlin-jvm")
    application
    alias(libs.plugins.kotlinPluginSerialization)
    alias(libs.plugins.shadowJar)
}

dependencies {
    implementation(libs.bundles.ktorServer)
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(libs.temporal)
    api(project(":common:worker"))
    implementation(project(":common:std"))
    api(project(":driver:api"))
    api(project(":assigner:api"))
    implementation(project(":assigner:core"))

    testImplementation(platform(libs.junitBom))
    testImplementation(platform(libs.gcloudBom))
    testImplementation(libs.junitJupiter)
    testImplementation(libs.kotlinCoroutinesTest)
    testImplementation(libs.bundles.testcontainers)
    testImplementation(project(":temporal:server"))
    testImplementation(project(":artifactStorage:gcp:server"))
    testImplementation(project(":artifactStorage:factory"))
    testImplementation(libs.bundles.ktorClient)
    testImplementation(project(":common:server"))
    testImplementation(project(":driver:core"))
    testImplementation(project(":aggregator:core"))
    testRuntimeOnly(libs.junitPlatformLauncher)
}

val main = "org.jetbrains.ifed.assigner.service.MainKt"
application {
    mainClass.set(main)
}

tasks.shadowJar {
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    manifest {
        attributes(mapOf("Main-Class" to main))
    }
}

tasks.test {
    systemProperty("projectDir", rootProject.projectDir.absolutePath)
    useJUnitPlatform()
}
