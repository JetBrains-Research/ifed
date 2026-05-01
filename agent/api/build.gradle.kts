plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":dataset:api"))
  api(project(":engine:api:common"))
}
