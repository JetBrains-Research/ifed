plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  api(project(":agent:core"))
  implementation(project(":agent:factory"))
  implementation(project(":engine:factory:sandbox:agent"))
  implementation(project(":common:std"))
  implementation(project(":assigner:client"))
  implementation(project(":dataset:facade"))
  implementation(project(":dataset:chronicleQueue"))
  implementation(project(":artifactStorage:factory"))
  implementation(libs.bundles.jackson)
  implementation(libs.jacksonYaml)
  implementation(libs.kotlinxCli)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.logging)
}

val main = "org.jetbrains.ifed.agent.hive.MainKt"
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
