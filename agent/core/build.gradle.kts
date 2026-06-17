plugins {
  id("buildsrc.convention.kotlin-jvm")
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
