plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(project(":engine:api:common"))
  implementation(project(":engine:api:agent"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:pool"))
  implementation(libs.kotlinxSerializationProto)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.protobuf)
}
