plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(libs.bundles.ktorServer)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.logging)
}

val main = "org.jetbrains.ifed.auth.apikey.MainKt"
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
