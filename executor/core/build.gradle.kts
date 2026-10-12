plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  api(project(":executor:api"))
  implementation(project(":engine:api:server"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":artifactStorage:gcp:client"))
  implementation(project(":common:std"))
  implementation(project(":common:temporal"))

  testImplementation(platform(libs.junitBom))
  testImplementation(platform(libs.gcloudBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.temporalTesting)
  testImplementation(project(":tool"))
  testImplementation(project(":common:serialize"))
  testImplementation(project(":engine:factory:inproc:server"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}
