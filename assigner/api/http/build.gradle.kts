plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(project(":common:std"))
  api(project(":artifactStorage:api"))
  api(project(":driver:api:http"))
}
