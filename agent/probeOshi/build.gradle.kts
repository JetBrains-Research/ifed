plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":agent:api"))
  implementation(libs.oshi)
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
}
