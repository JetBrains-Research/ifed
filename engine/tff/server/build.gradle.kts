import buildsrc.convention.PlatformDependencies.tffEngine

plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(tffEngine())
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.logging)
  api(project(":engine:api:common"))
  api(project(":engine:api:server"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

tasks.test {
  useJUnitPlatform()
}
