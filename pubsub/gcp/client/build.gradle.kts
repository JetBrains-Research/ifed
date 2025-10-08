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
    implementation(platform(libs.gcloudBom))
    implementation(libs.gcloudPubSub)
    implementation(project(":pubsub:api"))
}

kotlin {
    jvmToolchain(17)
}
