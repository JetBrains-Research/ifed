plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(platform(libs.grpcBom))
  api(libs.bundles.protobuf)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.kotlinxSerializationJson)
  implementation(libs.ktorSerializationJackson)
  implementation(libs.ktorSerializationKotlinxProtobuf)
  api(libs.jacksonYaml)
}
