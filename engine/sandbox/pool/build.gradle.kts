plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:transport"))
  implementation(libs.kotlinxCoroutines)
  implementation(platform(libs.grpcBom))
  implementation(libs.grpcKotlinStub)
  implementation(libs.logbackClassic)
  implementation(libs.grpcNetty)
}
