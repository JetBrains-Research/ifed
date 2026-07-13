import buildsrc.registerSurfaceTask

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":common:std"))
  api(project(":artifactStorage:api"))
  api(libs.temporal)
}

registerSurfaceTask()  // `./version` probe (meter service): the provided temporal api contract
