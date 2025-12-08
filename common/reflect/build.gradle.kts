plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(libs.kotlinReflect)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.kotlinxSerializationJson)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
}
