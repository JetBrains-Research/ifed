plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(project(":common:std"))
  implementation(project(":dataset:api"))
  implementation(libs.kotlinReflect)
  implementation(libs.kotlinxSerializationJson)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.logging)

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.mockk)
  testImplementation(kotlin("test"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}
