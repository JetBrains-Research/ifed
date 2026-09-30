plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.kotlinPluginSerialization)
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(libs.bundles.ktorServer)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.logging)
  implementation(libs.temporal)
  implementation(project(":common:worker"))
  implementation(project(":common:std"))
  implementation(project(":driver:api:temporal"))
  implementation(project(":driver:core"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":executor:client"))
  implementation(project(":engine:pytorch:common"))

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(platform(libs.gcloudBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.bundles.testcontainers)
  testImplementation(libs.bundles.ktorClient)
  testImplementation(project(":common:pyruntime"))
  testImplementation(project(":temporal:server"))
  testImplementation(project(":tool"))
  testImplementation(project(":assigner:server"))
  testImplementation(project(":driver:server"))
  testImplementation(project(":driver:client"))
  testImplementation(project(":executor:server"))
  testImplementation(project(":engine:factory:sandbox:server"))
  testImplementation(project(":engine:pytorch:server"))
  testImplementation(project(":agent:hive"))
  testImplementation(project(":common:serialize"))
  testImplementation(project(":artifactStorage:gcp:server"))
  testImplementation(project(":artifactStorage:factory"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}

val main = "org.jetbrains.ifed.driver.service.MainKt"
application {
  mainClass.set(main)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  duplicatesStrategy = DuplicatesStrategy.INCLUDE
  mergeServiceFiles()
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}

val tierNeedsVenv = extra["ifedTierNeedsVenv"] as Boolean
tasks.test {
  if (tierNeedsVenv) dependsOn(rootProject.tasks.named("setupPytorchVenv"))
  systemProperty("pytorch.test.venv", rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile.absolutePath)
  systemProperty("pytorch.native.libs", project(":engine:pytorch:agent").layout.buildDirectory.dir("native-libs").get().asFile.absolutePath)
  systemProperty("projectDir", rootProject.projectDir.absolutePath)
  systemProperty("java.util.logging.config.file", "${projectDir}/src/test/resources/logging.properties")
  jvmArgs(
    "--add-opens", "java.base/java.lang=ALL-UNNAMED",
    "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens", "java.base/java.io=ALL-UNNAMED",
    "--add-opens", "java.base/java.nio=ALL-UNNAMED",
    "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-opens", "java.base/java.util=ALL-UNNAMED",
    "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED"
  )
  usesService(gradle.sharedServices.registrations.getByName("dockerTestLimit").service)
}
