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

  testImplementation(kotlin("test"))
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.protobuf)
  testImplementation(project(":engine:sandbox:worker"))
}
