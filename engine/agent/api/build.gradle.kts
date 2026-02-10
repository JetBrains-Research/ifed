plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:api"))
  api(project(":dataset:api"))
}
