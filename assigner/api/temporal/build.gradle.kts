import buildsrc.registerSurfaceTask

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  api(libs.temporal)
  api(project(":assigner:api:http"))
}

registerSurfaceTask()  // `./version` probe (assigner service): full provided contract — api:temporal re-exposes api:http
