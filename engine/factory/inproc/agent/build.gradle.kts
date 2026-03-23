plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:api:common"))
  api(project(":engine:api:agent"))
  api(project(":engine:kotlin:agent"))
  api(project(":engine:pytorch:agent"))
}
