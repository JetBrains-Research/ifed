plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(platform(libs.grpcBom))
  api(libs.bundles.protobuf)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.ktorServer)
  implementation(project(":common:serialize"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
  testImplementation(libs.kotlinxCoroutines)
  testImplementation(libs.ktorClientCore)
  testImplementation(libs.ktorClientCio)
}
