plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(libs.bundles.testcontainers)
    implementation(project(":common:std"))
    implementation(project(":temporal:database"))
    implementation(libs.temporal)
}