plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:api:common"))
  api(project(":engine:api:agent"))
  implementation(project(":engine:kotlin:agent"))
}
