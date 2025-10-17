plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(libs.bundles.testcontainers)
    implementation(project(":common"))
    implementation(project(":workflow:temporal:database"))
}