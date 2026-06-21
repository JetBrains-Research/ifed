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
  implementation(libs.temporal)
  api(project(":common:worker"))
  implementation(project(":common:std"))
  implementation(project(":common:serialize"))
  api(project(":assigner:api:temporal"))
  api(project(":assigner:api:http"))
  api(project(":assigner:core"))
  implementation(project(":artifactStorage:factory"))

  testImplementation(libs.bundles.ktorClient)
  testImplementation(libs.bundles.jackson)
  testImplementation(libs.bundles.testcontainers)
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(platform(libs.gcloudBom))
  testImplementation(platform(libs.junitBom))
  testImplementation(project(":artifactStorage:factory"))
  testImplementation(project(":artifactStorage:gcp:server"))
  testImplementation(project(":common:serialize"))
  testImplementation(project(":common:server"))
  testImplementation(project(":driver:api:temporal"))
  testImplementation(project(":driver:core"))
  testImplementation(project(":executor:core"))
  testImplementation(project(":engine:factory:inproc:server"))
  testImplementation(project(":temporal:server"))
  testImplementation(project(":tool"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}

val main = "org.jetbrains.ifed.assigner.service.MainKt"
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
  useJUnitPlatform {
    if (!project.hasProperty("include.docker")) {
      excludeTags("docker")
    }
  }
  usesService(gradle.sharedServices.registrations.getByName("dockerTestLimit").service)
}
