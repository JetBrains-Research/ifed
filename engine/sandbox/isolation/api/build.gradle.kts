plugins {
  id("buildsrc.convention.kotlin-jvm")
  `java-test-fixtures`
}

dependencies {
  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testFixturesImplementation(project(":engine:sandbox:common"))
  testFixturesImplementation(project(":engine:sandbox:isolation:api"))
  testFixturesImplementation(kotlin("test"))
  testFixturesImplementation(platform(libs.junitBom))
  testFixturesImplementation(libs.junitJupiter)
}
