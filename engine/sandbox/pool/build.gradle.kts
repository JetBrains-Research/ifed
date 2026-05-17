plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(project(":engine:api:server"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:common"))
  implementation(project(":engine:sandbox:isolation:api"))
  implementation(libs.kotlinxCoroutines)
  implementation(libs.kotlinxSerializationProto)
  implementation(libs.kotlinxSerializationJson)
  implementation(platform(libs.grpcBom))
  implementation(libs.grpcKotlinStub)
  implementation(libs.bundles.logging)
  implementation(libs.grpcNetty)
  implementation(libs.grpcProtobuf)

  testImplementation(kotlin("test"))
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.protobuf)
  testImplementation(project(":engine:sandbox:worker"))
}
