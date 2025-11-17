plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(project(":driver:api"))
  implementation(project(":common:server")) // todo: make lighter
  implementation(project(":artifactStorage:factory"))
  implementation(libs.kotlinxCli)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.jackson)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.logbackClassic)
}

val main = "org.jetbrains.ifed.tool.MainKt"
application {
  mainClass.set(main)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}
