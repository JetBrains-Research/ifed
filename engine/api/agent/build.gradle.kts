plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  api(project(":engine:api:common"))
  implementation(libs.kotlinxSerializationProto)
}
