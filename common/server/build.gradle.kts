plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(platform(libs.grpcBom))
  api(libs.bundles.protobuf)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.ktorServer)
  implementation(project(":common:serialize"))
}
