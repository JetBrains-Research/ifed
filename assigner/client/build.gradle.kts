plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  api(project(":assigner:api:http"))
  implementation(project(":common:serialize"))
  implementation(libs.bundles.jackson)
  implementation(libs.bundles.ktorClient)
  implementation(libs.nimbusJoseJwt)
}
