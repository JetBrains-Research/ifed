plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(project(":engine:api"))
  implementation(project(":engine:server:api"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":common:serialize"))
  implementation(libs.kotlinxSerializationProto)
  implementation(libs.kotlinxIoCore)
}
