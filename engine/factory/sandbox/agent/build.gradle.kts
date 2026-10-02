plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

val workerJar by configurations.creating {
  isCanBeResolved = true
  isCanBeConsumed = false
}

dependencies {
  workerJar(project(path = ":engine:sandbox:agent:service", configuration = "shadow"))
  api(project(":engine:api:common"))
  api(project(":engine:api:agent"))
  api(project(":engine:sandbox:isolation:api"))
  implementation(project(":engine:sandbox:isolation:macos"))
  implementation(project(":engine:sandbox:isolation:linux"))
  api(project(":engine:sandbox:pool"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:common"))
  implementation(project(":engine:sandbox:agent:proxy"))
  implementation(libs.kotlinxSerializationProto)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.protobuf)

  testImplementation(kotlin("test"))
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(project(":tool"))
  testImplementation(project(":engine:kotlin:common"))
  testImplementation(testFixtures(project(":engine:kotlin:common")))
  testImplementation(project(":dataset:common"))
  testImplementation(project(":dataset:chronicleQueue"))
  testImplementation(project(":engine:sandbox:worker"))
  testImplementation(libs.grpcKotlinStub)
}

val pytorchNativeDir = project(":engine:pytorch:agent")
  .layout.buildDirectory.dir("native-libs").get().asFile

val tierNeedsNative = extra["ifedTierNeedsNative"] as Boolean
tasks.test {
  // build native-libs before the diagnostic reads them, so a parallel/--rerun-tasks rebuild can't race it
  if (tierNeedsNative) dependsOn(":engine:pytorch:agent:copyLibtorchDeps")
  jvmArgs(
    "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
    "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED"
  )
  systemProperty("pytorch.agent.bridge.path", pytorchNativeDir.absolutePath)
}

tasks.processResources {
  from(workerJar) {
    into("embedded")
    rename { "agent-worker.jar" }
  }
}
