plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(project(":assigner:api:http"))
  implementation(project(":common:serialize"))
  implementation(libs.bundles.jackson)
  implementation(libs.bundles.ktorClient)
}
