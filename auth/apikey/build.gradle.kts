plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(project(":common:serialize"))
  implementation(libs.bundles.ktorServer)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.logging)
  implementation(platform(libs.gcloudBom))
  implementation("com.google.auth:google-auth-library-oauth2-http")
  implementation(libs.nimbusJoseJwt)

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.ktorServerTestHost)
  testImplementation(kotlin("test"))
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
