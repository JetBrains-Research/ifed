plugins {
  id("buildsrc.convention.kotlin-jvm")
}

// Owns the agent-server-kotlin WIRE CONTRACT: projects the fixed kotlin engine envelopes (api:server + api:agent
// context types carried as opaque payloads inside sandbox.proto) to a proto descriptor. `./version` references the
// `wireSurface` task; the implementation lives here in the component, not in the versioning engine.
dependencies {
  implementation(project(":engine:api:server"))
  implementation(project(":engine:api:agent"))
  implementation(libs.kotlinxSerializationProto)
  implementation(libs.kotlinxSerializationJson)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

// Emit the wire surface JSON (a `wire` facet cli.py classifies via `buf breaking`) for the ./version probe.
val wireSurface by tasks.registering(JavaExec::class) {
  group = "versioning"
  description = "Write the agent-server-kotlin wire contract surface to build/wire-surface.json for ./version."
  mainClass.set("org.jetbrains.ifed.engine.kotlin.wire.WireSurfaceKt")
  classpath = sourceSets["main"].runtimeClasspath
  val out = layout.buildDirectory.file("wire-surface.json")
  args(out.get().asFile.absolutePath)
  outputs.file(out)
  outputs.upToDateWhen { false }  // a probe must always reflect current state
}
