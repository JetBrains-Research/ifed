plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(project(":driver:api:temporal"))
  implementation(project(":executor:api"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":artifactStorage:gcp:client"))
  implementation(project(":common:temporal"))
  implementation(project(":common:serialize"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.temporalTesting)
  testImplementation(libs.mockk)
  testRuntimeOnly(libs.junitPlatformLauncher)
}
