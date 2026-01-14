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
  implementation(project(":driver:server"))
  implementation(project(":driver:core"))
  implementation(project(":driver:api:temporal"))
  implementation(project(":driver:api:http"))
  implementation(project(":assigner:server"))
  implementation(project(":assigner:core"))
  implementation(project(":assigner:client"))
  implementation(project(":assigner:api:http"))
  implementation(project(":executor:server"))
  implementation(project(":executor:core"))
  implementation(project(":executor:api"))
  implementation(project(":agent:core"))
  implementation(project(":agent:hive"))
  implementation(project(":dataset:chronicleQueue"))
  implementation(project(":common:serialize"))
  implementation(project(":common:std"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":engine:kotlin"))
  implementation(kotlin("compiler-embeddable"))
  implementation(libs.temporal)
  implementation(libs.temporalTesting)
  implementation(libs.temporalTestServer)
}

val main = "org.jetbrains.ifed.tool.MainKt"
application {
  mainClass.set(main)
}

val generateBuildInfo by tasks.registering {
  val outputDir = layout.buildDirectory.dir("generated/buildInfo")
  val buildTimeFile = outputDir.map { it.file("buildTime.txt") }
  val versionFile = outputDir.map { it.file("version.txt") }

  outputs.file(buildTimeFile)
  outputs.file(versionFile)

  // Force task to always run (never up-to-date)
  outputs.upToDateWhen { false }

  doLast {
    buildTimeFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(System.currentTimeMillis().toString())
    }

    val gitSha = try {
      val process = ProcessBuilder("git", "rev-parse", "--short=8", "HEAD")
        .directory(project.rootDir)
        .start()
      process.inputStream.bufferedReader().readText().trim()
    } catch (e: Exception) {
      println("Warning: Failed to get git SHA: ${e.message}")
      "unknown"
    }

    versionFile.get().asFile.apply {
      writeText(gitSha)
    }

    println("Generated version info: $gitSha")
  }
}

tasks.processResources {
  dependsOn(generateBuildInfo)
  from(generateBuildInfo)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  isZip64 = true

  // Exclude signature files that cause security issues
  exclude("META-INF/*.SF")
  exclude("META-INF/*.DSA")
  exclude("META-INF/*.RSA")

  // Exclude logback configs from dependencies
  exclude("logback.xml")
  exclude("logback-test.xml")

  // Use ServiceFileTransformer properly - it handles merging automatically
  mergeServiceFiles()

  manifest {
    attributes(
      mapOf(
        "Main-Class" to main,
        "Add-Opens" to "java.base/java.lang java.base/java.lang.reflect java.base/java.io java.base/java.util java.base/java.nio java.base/sun.nio.ch java.base/java.nio.channels.spi",
        "Add-Exports" to "java.base/jdk.internal.ref java.base/sun.nio.ch jdk.unsupported/sun.misc"
      )
    )
  }
}

// Task to add logback.xml after shadowJar is built
val addLogbackToShadowJar by tasks.registering(Exec::class) {
  dependsOn(tasks.shadowJar)
  val jarFile = tasks.shadowJar.get().archiveFile.get().asFile
  val logbackDir = file("src/main/resources")
  workingDir = logbackDir
  commandLine("jar", "uf", jarFile.absolutePath, "logback.xml")
}

tasks.shadowJar {
  finalizedBy(addLogbackToShadowJar)
}
