plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
  application
}

application {
  mainClass.set("org.jetbrains.ifed.engine.kotlin.MainKt")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.logbackClassic)
  api(project(":engine:api"))
  implementation(project(":common:std"))
  implementation(project(":dataset:api"))
  implementation("org.jetbrains.kotlin:kotlin-scripting-jsr223")
  implementation("org.jetbrains.kotlin:kotlin-reflect")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-protobuf:1.6.0")
  implementation("org.apache.commons:commons-text:1.12.0")

  testImplementation(kotlin("test"))
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
  testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable")
}
