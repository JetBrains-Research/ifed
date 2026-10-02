plugins {
  id("buildsrc.convention.kotlin-jvm")
}

// Bake agent/VERSION into the jar so AgentRuntime can report its build version at runtime.
val generateAgentVersion by tasks.registering {
  val versionSource = file("$projectDir/../VERSION")
  val versionFile = layout.buildDirectory.file("generated/agentVersion/agent-version.txt")
  inputs.file(versionSource)
  outputs.file(versionFile)
  doLast {
    versionFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(versionSource.readText().trim())
    }
  }
}

tasks.processResources {
  from(generateAgentVersion)
}

dependencies {
  implementation(project(":common:std"))
  implementation(project(":engine:sandbox:api"))
  api(project(":engine:api:agent"))
  api(project(":agent:api"))
  api(project(":population"))
  api(project(":engine:factory:sandbox:agent"))
  implementation(project(":dataset:common"))
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.kotlinCoroutinesSlf4j)
  compileOnly(libs.logbackClassic)
  implementation(libs.bundles.ktorClient)
  implementation(project(":assigner:client"))
  implementation(project(":artifactStorage:factory"))

  testImplementation(project(":dataset:chronicleQueue"))
  testImplementation(project(":common:serialize"))
  testImplementation(libs.bundles.logging)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.mockk)
  testImplementation(kotlin("test"))
}

tasks.test {
  jvmArgs(
    "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
    "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED"
  )
}
