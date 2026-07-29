plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(project(":driver:api:temporal"))
  implementation(project(":executor:api"))
  implementation(project(":meter:api:temporal"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":artifactStorage:gcp:client"))
  implementation(project(":common:temporal"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.temporalTesting)
  testImplementation(libs.mockk)
  testImplementation(libs.bundles.jackson)
  testImplementation(project(":meter:core"))
  testImplementation(project(":artifactStorage:factory"))
  testImplementation(project(":common:serialize"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}
