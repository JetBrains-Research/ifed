plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":engine:sandbox:isolation:api"))
  implementation(project(":engine:sandbox:common"))
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(testFixtures(project(":engine:sandbox:isolation:api")))
}
