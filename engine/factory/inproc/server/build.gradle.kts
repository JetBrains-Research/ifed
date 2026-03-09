plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:api:common"))
  api(project(":engine:api:server"))
  implementation(project(":engine:kotlin:server"))
  implementation(project(":engine:tff:server"))
  implementation(project(":engine:pytorch:server"))
}
