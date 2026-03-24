plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.jacksonModule)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
}
