plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":executor:api"))
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.jackson)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.bundles.ktorServer)
  testRuntimeOnly(libs.junitPlatformLauncher)
}
