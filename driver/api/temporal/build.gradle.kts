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
