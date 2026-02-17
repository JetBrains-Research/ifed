plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:common"))
  implementation(libs.kotlinxCoroutines)
  implementation(platform(libs.grpcBom))
  implementation(libs.grpcNetty)
  implementation(libs.grpcKotlinStub)
  implementation(libs.logbackClassic)
}
