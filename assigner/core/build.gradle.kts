plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.ktorClient)
  implementation(project(":driver:api:temporal"))
  implementation(project(":artifactStorage:gcp:client"))
  implementation(project(":artifactStorage:factory"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
  testImplementation(kotlin("test"))
}
