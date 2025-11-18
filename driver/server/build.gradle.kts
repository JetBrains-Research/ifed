plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.kotlinPluginSerialization)
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(libs.bundles.ktorServer)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.logbackClassic)
  implementation(libs.temporal)
  implementation(project(":common:worker"))
  implementation(project(":common:std"))
  implementation(project(":driver:api"))
  implementation(project(":driver:core"))

  testImplementation(platform(libs.junitBom))
  testImplementation(platform(libs.gcloudBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.bundles.testcontainers)
  testImplementation(project(":temporal:server"))
  testApi(project(":assigner:server"))
  testApi(project(":driver:server"))
  testApi(project(":executor:server"))
  testImplementation(project(":artifactStorage:gcp:server"))
  testApi(project(":artifactStorage:factory"))
  testImplementation(libs.bundles.ktorClient)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

val main = "org.jetbrains.ifed.driver.service.MainKt"
application {
  mainClass.set(main)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  duplicatesStrategy = DuplicatesStrategy.INCLUDE
  mergeServiceFiles()
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}

tasks.test {
  systemProperty("projectDir", rootProject.projectDir.absolutePath)
  useJUnitPlatform()
}
