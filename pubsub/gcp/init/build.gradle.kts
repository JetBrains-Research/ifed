plugins {
    id("buildsrc.convention.kotlin-jvm")
    application
    alias(libs.plugins.shadowJar)
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(platform(libs.gcloudBom))
    implementation(libs.gcloudPubSub)
    implementation(project(":common"))
    implementation(project(":pubsub:api"))
    implementation(project(":pubsub:gcp:client"))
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