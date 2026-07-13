plugins {
  id("buildsrc.convention.kotlin-jvm")
}

// Spike/seed for the agent-server-kotlin wire contract: projects the FIXED kotlin engine wire envelopes
// (engine:api:{server,agent} context types) to a proto descriptor for `buf breaking`. Depends only on the
// interface modules + kotlinx-proto — NO :tool/pytorch, so no native compile.
dependencies {
  implementation(project(":engine:kotlin:common"))
  implementation(project(":engine:api:server"))
  implementation(project(":engine:api:agent"))
  implementation(libs.kotlinxSerializationProto)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
}
