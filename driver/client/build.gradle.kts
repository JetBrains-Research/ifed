plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(project(":driver:api"))
  implementation(project(":common:server"))
  implementation(project(":artifactStorage:factory"))
  implementation(libs.kotlinxCli)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.logbackClassic)

  implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.15.0")
  implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.15.0")
}

val main = "org.jetbrains.ifed.driver.client.MainKt"
application {
  mainClass.set(main)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}
