import buildsrc.registerSurfaceTask

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(project(":common:std"))
  api(project(":artifactStorage:api"))
  api(project(":common:types"))
  api(project(":engine:api:common"))
  api(project(":population"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.jacksonModule)
  testImplementation(kotlin("test"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}

registerSurfaceTask()  // `./version` probe (agent-server-transport): the agent-facing wire contract + its api-closure
