plugins {
  id("buildsrc.convention.kotlin-jvm")
  `java-test-fixtures`
}

dependencies {
  testFixturesImplementation(project(":engine:sandbox:common"))
  testFixturesImplementation(project(":engine:sandbox:isolation:api"))
  testFixturesImplementation(kotlin("test"))
  testFixturesImplementation(platform(libs.junitBom))
  testFixturesImplementation(libs.junitJupiter)
}
