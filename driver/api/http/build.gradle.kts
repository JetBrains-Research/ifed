plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":common:std"))
  implementation(libs.bundles.kotlinxEcosystem)
  api(project(":engine:api"))
  api(project(":dataset:api"))
  api(project(":artifactStorage:api"))
  api(project(":population"))
}
