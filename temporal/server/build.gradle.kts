plugins {
    id("buildsrc.convention.kotlin-jvm")
}

// todo: move to ifed/temporal
dependencies {
    implementation(platform(libs.grpcBom))
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(libs.bundles.testcontainers)
    implementation(project(":common:std"))
    implementation(project(":temporal:database"))
    implementation(libs.temporal)
}