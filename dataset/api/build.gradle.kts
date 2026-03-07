plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(project(":common:std"))
  implementation(libs.kotlinReflect)
  implementation(libs.kotlinxSerializationJson)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testRuntimeOnly(libs.junitPlatformLauncher)
}
