plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  api(project(":engine:api:common"))
  api(project(":dataset:api"))
  implementation(libs.kotlinxSerializationProto)

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
  testImplementation(kotlin("test"))
  testImplementation(libs.kotlinxSerializationJson)
}
