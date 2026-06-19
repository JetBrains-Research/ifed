plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.logging)
  implementation(platform(libs.gcloudBom))
  implementation(libs.gcloudStorage)
  implementation(project(":artifactStorage:factory"))

  testImplementation(project(":artifactStorage:gcp:server"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.bundles.testcontainers)
  testImplementation(libs.kotlinCoroutinesTest)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

tasks.test {
  systemProperty("projectDir", rootProject.projectDir.absolutePath)
  useJUnitPlatform {
    if (!project.hasProperty("include.docker")) {
      excludeTags("docker")
    }
  }
}
