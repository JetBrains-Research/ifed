plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(project(":driver:api:temporal"))
  implementation(project(":assigner:api:temporal"))
  implementation(project(":artifactStorage:gcp:client"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":common:temporal"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.temporalTesting)
  testImplementation(libs.mockk)
  testRuntimeOnly(libs.junitPlatformLauncher)
  testImplementation(kotlin("test"))
}
