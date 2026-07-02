plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
}
