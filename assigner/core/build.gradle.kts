plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(project(":driver:api"))
  implementation(project(":assigner:api"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":common:temporal"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.temporalTesting)
  testImplementation(libs.mockito)    // todo: replace with mockk
  testImplementation(libs.mockk)
  testRuntimeOnly(libs.junitPlatformLauncher)
  testImplementation(kotlin("test"))
}
