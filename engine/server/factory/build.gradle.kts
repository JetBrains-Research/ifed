plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:api"))
  api(project(":engine:server:api"))
  implementation(project(":engine:server:kotlin"))
  implementation(project(":engine:server:tff"))
}
