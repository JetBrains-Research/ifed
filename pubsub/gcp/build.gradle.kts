plugins {
    kotlin("jvm")
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(libs.bundles.protobuf)
    implementation(libs.gcloudPubSub)
    implementation(project(":pubsub"))
}

kotlin {
    jvmToolchain(17)
}
