plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:common"))
  implementation(project(":engine:sandbox:isolation:linux"))
  implementation(libs.kotlinxCoroutines)
  implementation(platform(libs.grpcBom))
  implementation(libs.grpcNetty)
  implementation(libs.grpcKotlinStub)
  implementation(libs.bundles.protobuf)
  implementation(libs.logbackClassic)
}
