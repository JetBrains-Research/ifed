plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":common:std"))
  implementation(project(":common:serialize"))
  implementation(project(":dataset:api"))
  implementation(libs.jacksonModule)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(project(":common:safetensors"))
}


tasks.test {
  maxHeapSize = "4g"
}

tasks.named<Copy>("processResources") {
  exclude("**/__pycache__/**")
}
