plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:api:common"))
  api(project(":engine:api:server"))
  implementation(project(":engine:server:kotlin"))
  implementation(project(":engine:server:tff"))
}
