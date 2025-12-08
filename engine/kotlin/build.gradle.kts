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
  implementation(libs.kotlinReflect)
  api(project(":engine:api"))
  implementation(project(":common:reflect"))
  implementation(project(":common:std"))
  implementation(project(":dataset:api"))
  implementation("org.jetbrains.kotlin:kotlin-scripting-jsr223") // todo: replace with buildSrc
  implementation("org.apache.commons:commons-text:1.12.0")

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable")
}
