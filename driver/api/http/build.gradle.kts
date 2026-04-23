plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":common:std"))
  implementation(libs.bundles.kotlinxEcosystem)
  api(project(":common:types"))
  api(project(":engine:api:common"))
  api(project(":dataset:api"))
  api(project(":artifactStorage:api"))
  api(project(":population"))
  api(project(":assigner:api:http"))
}
