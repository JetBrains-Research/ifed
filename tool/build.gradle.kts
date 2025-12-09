plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(libs.kotlinxCli)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.jackson)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.logbackClassic)
  implementation(project(":driver:client"))
  implementation(project(":common:serialize"))
  implementation(project(":artifactStorage:factory"))

  //implementation(kotlin("scripting-jsr223"))
  //implementation(kotlin("scripting-common"))
  //implementation(kotlin("scripting-jvm"))
  //implementation(kotlin("scripting-jvm-host"))
  implementation(kotlin("compiler-embeddable"))
}

val main = "org.jetbrains.ifed.tool.MainKt"
application {
  mainClass.set(main)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  mergeServiceFiles()
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}
