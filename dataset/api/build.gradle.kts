plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(project(":common:std"))
  implementation(libs.kotlinReflect)
  implementation(libs.kotlinxSerializationJson)
}
