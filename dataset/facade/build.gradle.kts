plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(project(":dataset:api"))
  implementation(libs.kotlinReflect)
  implementation(libs.kotlinxSerializationJson)
  implementation(libs.byteBuddy)
}
