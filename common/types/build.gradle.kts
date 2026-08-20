plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":common:std"))
  api(project(":engine:api:common"))
  api(project(":population"))
  implementation(libs.bundles.logging)

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
  testImplementation(kotlin("test"))
}
