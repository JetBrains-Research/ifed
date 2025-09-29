plugins {
    application
    kotlin("jvm")
    alias(libs.plugins.shadowJar)
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(libs.gcloudPubSub)
    implementation(project(":common"))
}

kotlin {
    jvmToolchain(17)
}

val main = "org.jetbrains.ifed.pubsub.gcp.init.MainKt"
application {
    mainClass.set(main)
}

tasks.shadowJar {
    archiveClassifier.set("all")
    manifest {
        attributes(mapOf("Main-Class" to main))
    }
}