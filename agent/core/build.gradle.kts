plugins {
  id("buildsrc.convention.kotlin-jvm")
}

// Bake the agent's derived version (versions/agent-sdk.json) into the jar so AgentRuntime reports it at runtime.
val generateAgentVersion by tasks.registering {
  val snapshot = rootProject.file("versions/agent-sdk.json")
  val versionFile = layout.buildDirectory.file("generated/agentVersion/agent-version.txt")
  inputs.file(snapshot)
  outputs.file(versionFile)
  doLast {
    val v = buildsrc.SurfaceProbe.snapshotVersion(snapshot)
      ?: error("versions/agent-sdk.json missing or unversioned — run ./version to seed agent-sdk")
    versionFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(v)
    }
  }
}

tasks.processResources {
  from(generateAgentVersion)
}

dependencies {
  implementation(project(":common:std"))
  api(project(":engine:api:agent"))
  api(project(":agent:api"))
  api(project(":population"))
  api(project(":engine:factory:sandbox:agent"))
  implementation(project(":dataset:common"))
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.kotlinCoroutinesSlf4j)
  implementation(libs.bundles.logging)
  implementation(libs.bundles.ktorClient)
  implementation(libs.oshi)
  implementation(project(":assigner:client"))
  implementation(project(":artifactStorage:factory"))

  testImplementation(project(":dataset:chronicleQueue"))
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
