plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":engine:sandbox:isolation:api"))
  implementation(project(":engine:sandbox:common"))
  implementation(libs.logbackClassic)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.junitPlatformLauncher)
  testImplementation(libs.testcontainers)
  testImplementation(libs.testcontainersJunit)
  testImplementation(testFixtures(project(":engine:sandbox:isolation:api")))
  testImplementation(project(":engine:sandbox:isolation:factory"))
}
