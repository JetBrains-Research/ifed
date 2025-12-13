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
  implementation(kotlin("compiler-embeddable"))
}

val main = "org.jetbrains.ifed.tool.MainKt"
application {
  mainClass.set(main)
}

// Generate build info
val generateBuildInfo by tasks.registering {
  val outputDir = layout.buildDirectory.dir("generated/buildInfo")
  val buildTimeFile = outputDir.map { it.file("buildTime.txt") }

  outputs.file(buildTimeFile)

  doLast {
    buildTimeFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(System.currentTimeMillis().toString())
    }
  }
}

tasks.processResources {
  dependsOn(generateBuildInfo)
  from(generateBuildInfo)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  mergeServiceFiles()
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}
