import buildsrc.registerSurfaceTask

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":common:std"))
  api(project(":artifactStorage:api"))
  api(libs.temporal)
  api(project(":engine:api:common"))
}

registerSurfaceTask()  // `./version` probe (executor service): the flat provided api contract
