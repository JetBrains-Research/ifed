plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(platform(libs.grpcBom))
  api(libs.bundles.protobuf)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.ktorServer)
  implementation(libs.ktorServerMetricsMicrometer)
  implementation(project(":common:serialize"))
  implementation(project(":common:telemetry"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
  testImplementation(libs.kotlinxCoroutines)
  testImplementation(libs.ktorClientCore)
  testImplementation(libs.ktorClientCio)
}
