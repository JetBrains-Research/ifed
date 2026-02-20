plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:sandbox:isolation:api"))
  implementation(project(":engine:sandbox:isolation:macos"))
  implementation(project(":engine:sandbox:isolation:linux"))
  implementation(project(":engine:sandbox:common"))
  implementation(libs.logbackClassic)
}
