plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  api(project(":engine:api:common"))
  api(libs.kotlinxSerializationProto)
}
