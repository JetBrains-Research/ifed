plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":meter:api:temporal"))
  api(project(":artifactStorage:api"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":artifactStorage:gcp:client"))
  implementation(project(":common:std"))
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.jackson)
  implementation(libs.bundles.logging)

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.mockk)
  testImplementation(kotlin("test"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}
