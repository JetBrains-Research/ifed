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
  implementation(project(":common:metrics"))
  implementation(project(":common:serialize"))
  implementation(project(":common:std"))
  implementation(project(":common:pyruntime"))
  implementation(project(":executor:api"))
  implementation(project(":engine:factory:sandbox:server"))
  implementation(project(":engine:pytorch:server"))
  api(project(":executor:core"))

  testImplementation(platform(libs.junitBom))
  testImplementation(kotlin("test"))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.temporalTesting)
  testImplementation(libs.bundles.ktorClient)
  testImplementation(project(":tool"))
  testImplementation(project(":artifactStorage:factory"))
  testImplementation(project(":common:serialize"))
  testImplementation(project(":engine:factory:inproc:server"))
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
}
