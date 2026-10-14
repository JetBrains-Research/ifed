plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:common"))
  api(project(":engine:sandbox:isolation:api"))
  implementation(libs.kotlinxCoroutines)
  implementation(platform(libs.grpcBom))
  implementation(libs.grpcNetty)
  implementation(libs.grpcKotlinStub)
  implementation(libs.bundles.protobuf)
  implementation(libs.bundles.logging)
  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
}
