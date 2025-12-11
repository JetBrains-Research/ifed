plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":driver:api:http"))
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.jackson)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.logbackClassic)
  implementation(project(":common:serialize"))
}
