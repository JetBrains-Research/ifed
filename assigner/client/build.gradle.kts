plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  api(project(":assigner:api:http"))
  implementation(project(":common:serialize"))
  implementation(libs.bundles.jackson)
  implementation(libs.bundles.ktorClient)

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation("io.ktor:ktor-client-mock:3.0.1")
  testImplementation(kotlin("test"))
}
