plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)

    implementation(project(":pubsub:api"))
    implementation(project(":pubsub:gcp:client"))

    implementation(project(":pubsub:gcp:init"))
    implementation(platform(libs.gcloudBom))
    implementation(libs.gcloudPubSub)
    implementation(libs.bundles.testcontainers)
}