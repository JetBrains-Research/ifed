plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":artifactStorage:api"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

tasks.test {
  useJUnitPlatform()
}
