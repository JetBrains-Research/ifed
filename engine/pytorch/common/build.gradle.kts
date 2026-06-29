plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:api:server"))
  implementation(project(":common:std"))
  implementation(project(":common:serialize"))
  implementation(project(":dataset:api"))
  implementation(libs.jacksonModule)
  implementation(libs.jacksonToml)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(project(":common:safetensors"))
}


val tierNeedsVenv = extra["ifedTierNeedsVenv"] as Boolean
tasks.test {
  if (tierNeedsVenv) dependsOn(":setupPytorchVenv")
  maxHeapSize = "4g"
  systemProperty(
    "pytorch.test.venv",
    rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile.absolutePath
  )
}

tasks.named<Copy>("processResources") {
  exclude("**/__pycache__/**")
}
