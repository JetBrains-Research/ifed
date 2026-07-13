plugins {
  id("buildsrc.convention.kotlin-jvm")
}

// Spike only: depends on the REAL kotlin engine wire serializer (createSerializer) via :engine:kotlin:common's
// main jar — which pulls kotlinx-proto but NOT :tool/pytorch (that's test-scoped there), so no native compile.
dependencies {
  implementation(project(":engine:kotlin:common"))
  implementation(libs.kotlinxSerializationProto)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
}
