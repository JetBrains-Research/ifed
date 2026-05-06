plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(libs.bundles.ktorServer)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.logging)
  implementation(libs.nimbusJoseJwt)
  implementation(platform(libs.gcloudBom))
  implementation("com.google.auth:google-auth-library-oauth2-http")

  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(platform(libs.junitBom))
  testRuntimeOnly(libs.junitPlatformLauncher)
}

val main = "org.jetbrains.ifed.auth.agent.MainKt"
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
  useJUnitPlatform()
}
