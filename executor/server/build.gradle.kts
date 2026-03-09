plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.kotlinPluginSerialization)
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(libs.bundles.ktorServer)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.logging)
  implementation(project(":common:worker"))
  implementation(project(":common:std"))
  implementation(project(":executor:api"))
  implementation(project(":engine:factory:sandbox:server"))
  api(project(":executor:core"))

  testImplementation(platform(libs.junitBom))
  testImplementation(platform(libs.gcloudBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.bundles.testcontainers)
  testImplementation(project(":temporal:server"))
  testImplementation(libs.bundles.ktorClient)
  testImplementation(project(":tool"))
  testImplementation(project(":artifactStorage:factory"))
  testImplementation(project(":common:serialize"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}

val main = "org.jetbrains.ifed.executor.service.MainKt"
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
  usesService(gradle.sharedServices.registrations.getByName("dockerTestLimit").service)
}
