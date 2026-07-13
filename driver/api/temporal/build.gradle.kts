import buildsrc.registerSurfaceTask

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  api(libs.temporal)
  api(project(":driver:api:http"))
  api(project(":assigner:api:http"))
  implementation(project(":common:std"))
}

registerSurfaceTask()  // `./version` probe (driver service): full provided contract — api:temporal re-exposes api:http
