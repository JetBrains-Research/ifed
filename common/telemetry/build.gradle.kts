plugins {
  id("buildsrc.convention.kotlin-jvm")
}

// Bake the project version into the jar so AppTelemetry can tag ifed_build_info at runtime.
val generateVersionInfo by tasks.registering {
  val versionValue = project.version.toString()
  val versionFile = layout.buildDirectory.file("generated/version/ifed-build-version.txt")
  inputs.property("version", versionValue)
  outputs.file(versionFile)
  doLast {
    versionFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(versionValue)
    }
  }
}

tasks.processResources {
  from(generateVersionInfo)
}

dependencies {
  api(platform(libs.micrometerBom))
  api(libs.micrometerCore)
  api(libs.micrometerRegistryPrometheus)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
}
