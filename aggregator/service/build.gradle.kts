plugins {
    id("buildsrc.convention.kotlin-jvm")
    application
    alias(libs.plugins.kotlinPluginSerialization)
    alias(libs.plugins.protobuf)
    alias(libs.plugins.shadowJar)
}

dependencies {
    implementation(libs.bundles.ktorServer)
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(libs.bundles.protobuf)
    implementation(project(":common"))
    implementation(project(":objectStorage:api"))
    implementation(project(":objectStorage:factory"))
    implementation(project(":pubsub:api"))
    implementation(project(":pubsub:gcp:client"))
    implementation(project(":aggregator:api"))
    implementation(project(":aggregator:engine:api"))
    implementation(project(":aggregator:engine:json"))
    implementation(project(":aggregator:engine:tff"))

    testImplementation(project(":pubsub:gcp:init"))
    testImplementation(project(":pubsub:gcp:server"))
    testImplementation(project(":objectStorage:gcp:server"))
    testImplementation(platform(libs.junitBom))
    testImplementation(platform(libs.gcloudBom))
    testImplementation(libs.gcloudPubSub)
    testImplementation(libs.gcloudStorage)
    testImplementation(libs.junitJupiter)
    testImplementation(libs.kotlinCoroutinesTest)
    testImplementation(libs.bundles.testcontainers)
    testRuntimeOnly(libs.junitPlatformLauncher)
}

val main = "org.jetbrains.ifed.aggregator.service.MainKt"
application {
    mainClass.set(main)
}

tasks.shadowJar {
    archiveClassifier.set("all")
    manifest {
        attributes(mapOf("Main-Class" to main))
    }
}

tasks.test {
    systemProperty("projectDir", rootProject.projectDir.absolutePath)
    useJUnitPlatform()
}
