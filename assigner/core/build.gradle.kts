plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.ktorClient)
  implementation(libs.logstashLogbackEncoder)
  implementation(project(":driver:api:temporal"))
  implementation(project(":artifactStorage:gcp:client"))
  implementation(project(":artifactStorage:factory"))

  testImplementation(libs.logbackClassic)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.mockk)
  testImplementation(libs.temporalTesting)
  testImplementation(kotlin("test"))
}
