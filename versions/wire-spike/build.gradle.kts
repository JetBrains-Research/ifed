plugins {
  id("buildsrc.convention.kotlin-jvm")
}

// Seed for the agent-server-kotlin wire contract: projects the FIXED kotlin engine wire envelopes
// (engine:api:{server,agent} context types) to a proto descriptor for `buf breaking`. Depends only on the
// interface modules + kotlinx-proto — NO :tool/pytorch, so no native compile.
dependencies {
  implementation(project(":engine:api:server"))
  implementation(project(":engine:api:agent"))
  implementation(libs.kotlinxSerializationProto)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

// Emit the wire descriptor to a stable path for `./version`'s buf-based contract probe (versions/probe_wire.py).
val wireContract by tasks.registering(JavaExec::class) {
  group = "versioning"
  description = "Write the agent-server-kotlin wire descriptor (proto2) to build/wire/agent-server-kotlin.proto."
  mainClass.set("org.jetbrains.ifed.versions.wirespike.WireContractMainKt")
  classpath = sourceSets["main"].runtimeClasspath
  val outFile = layout.buildDirectory.file("wire/agent-server-kotlin.proto")
  args(outFile.get().asFile.absolutePath)
  outputs.file(outFile)
  outputs.upToDateWhen { false }  // a probe must always reflect current state
}
