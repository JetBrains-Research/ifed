plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":engine:api"))
  implementation(project(":engine:server:api"))
}
