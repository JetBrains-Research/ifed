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
  implementation(libs.bundles.ktorServer)
  implementation(project(":common:server"))
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.logging)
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
  implementation(project(":engine:factory:sandbox:server"))
  implementation(project(":engine:factory:sandbox:agent"))
  implementation(project(":agent:factory"))
  implementation(project(":agent:core"))
  implementation(project(":agent:hive"))
  implementation(project(":dataset:common"))
  implementation(project(":dataset:chronicleQueue"))
  implementation(project(":common:serialize"))
  implementation(project(":common:std"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":engine:kotlin:common"))
  implementation(kotlin("compiler-embeddable"))
  implementation(libs.temporal)
  implementation(libs.temporalTesting)
  implementation(libs.temporalTestServer)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

tasks.withType<Test> {
  jvmArgs(
    "--add-opens", "java.base/java.lang=ALL-UNNAMED",
    "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens", "java.base/java.io=ALL-UNNAMED",
    "--add-opens", "java.base/java.nio=ALL-UNNAMED",
    "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-opens", "java.base/java.util=ALL-UNNAMED"
  )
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

  // Use git HEAD as input so the task only reruns when the commit changes,
  // not on every build invocation (which was causing cascading jar rebuilds during tests).
  val gitHead = rootProject.file(".git/HEAD")
  if (gitHead.exists()) {
    inputs.file(gitHead)
    val ref = gitHead.readText().trim()
    if (ref.startsWith("ref: ")) {
      val refFile = rootProject.file(".git/${ref.removePrefix("ref: ")}")
      if (refFile.exists()) inputs.file(refFile)
    }
  }

  doLast {
    buildTimeFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(System.currentTimeMillis().toString())
    }

    versionFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText("PENDING")
    }
  }
}

tasks.processResources {
  dependsOn(generateBuildInfo)
  from(generateBuildInfo)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  isZip64 = true


  exclude("META-INF/*.SF")
  exclude("META-INF/*.DSA")
  exclude("META-INF/*.RSA")
  exclude("logback.xml")
  exclude("logback-test.xml")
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
