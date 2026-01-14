plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":common:std"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(kotlin("test"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}

tasks.test {
  useJUnitPlatform()
}
