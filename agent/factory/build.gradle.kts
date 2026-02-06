plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":agent:core"))
  api(project(":dataset:api"))
  implementation(project(":dataset:chronicleQueue"))
  implementation(project(":assigner:client"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":population"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(kotlin("test"))
}

tasks.test {
  jvmArgs(
    "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
    "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED",
    "--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac=ALL-UNNAMED",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED"
  )
}

abstract class GenerateVersionTask : DefaultTask() {
  @get:Input
  abstract val version: Property<String>
  
  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty
  
  @TaskAction
  fun generate() {
    val versionFile = outputDir.get().asFile.resolve("org/jetbrains/ifed/agent/factory/Version.kt")
    versionFile.parentFile.mkdirs()
    versionFile.writeText("""
      package org.jetbrains.ifed.agent.factory
      
      object Version {
        const val value = "${version.get()}"
      }
    """.trimIndent())
  }
}

val generateVersionFile = tasks.register<GenerateVersionTask>("generateVersionFile") {
  version.set(project.version.toString())
  outputDir.set(layout.buildDirectory.dir("generated/kotlin"))
}

kotlin.sourceSets.main {
  kotlin.srcDir(generateVersionFile.map { it.outputDir })
}

tasks.named("compileKotlin") {
  dependsOn(generateVersionFile)
}
