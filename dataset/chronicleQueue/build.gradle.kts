plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(project(":dataset:api"))
  implementation(libs.chronicleQueue) // todo: move to buildSrc chronicleQueue = "5.26ea0"
  implementation(libs.logbackClassic)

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
