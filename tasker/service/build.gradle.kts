plugins {
    id("buildsrc.convention.kotlin-jvm")
    application
    alias(libs.plugins.shadowJar)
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
    implementation(project(":tasker:temporal"))

    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testImplementation(libs.kotlinCoroutinesTest)
    testImplementation(libs.bundles.testcontainers)
    testImplementation(project(":temporal:server"))
    testRuntimeOnly(libs.junitPlatformLauncher)
    testImplementation(libs.bundles.ktorClient)
}

val main = "org.jetbrains.ifed.tasker.service.MainKt"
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
