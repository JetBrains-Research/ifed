plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.jacksonBom)
  implementation(libs.bundles.ktorServer)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.logging)
  implementation(libs.grpcBom)
  implementation(libs.temporal)
  implementation(libs.nettyTcnative)
  implementation(project(":common:telemetry"))
  api(project(":common:server"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.temporalTesting)
  testImplementation(project(":common:temporal"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}
