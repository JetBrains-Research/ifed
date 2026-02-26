plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
  `java-test-fixtures`
}

dependencies {
  api(libs.bundles.kotlinxEcosystem)
  api(libs.kotlinReflect)
  api(project(":engine:api:common"))
  api(project(":common:std"))
  implementation(project(":dataset:api"))
  implementation(libs.apacheCommonsText)
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(project(":tool"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
}
