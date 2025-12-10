plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  api(project(":executor:api"))
  implementation(project(":engine:json"))
  implementation(project(":engine:tff:server"))
  implementation(project(":engine:kotlin"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":common:std"))
  implementation(project(":common:temporal"))

  testImplementation(platform(libs.junitBom))
  testImplementation(platform(libs.gcloudBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testRuntimeOnly(libs.junitPlatformLauncher)
}
