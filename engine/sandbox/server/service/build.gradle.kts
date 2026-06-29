plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:worker"))
  implementation(project(":engine:sandbox:common"))
  implementation(project(":engine:sandbox:isolation:linux"))
  implementation(project(":engine:sandbox:isolation:macos"))
  implementation(project(":engine:kotlin:server"))
  implementation(project(":engine:tff:server"))
  implementation(project(":engine:pytorch:server"))
  implementation(platform(libs.grpcBom))
  implementation(libs.bundles.protobuf)
  implementation(libs.grpcNetty)
  implementation(libs.bundles.logging)
  implementation(libs.kotlinxCli)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
}

val main = "org.jetbrains.ifed.engine.sandbox.server.service.MainKt"
application {
  mainClass.set(main)
}

tasks.jar {
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}

tasks.shadowJar {
  archiveClassifier.set("all")
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}

val tierNeedsVenv = extra["ifedTierNeedsVenv"] as Boolean
tasks.test {
  if (tierNeedsVenv) dependsOn(rootProject.tasks.named("setupPytorchVenv"))
  systemProperty("pytorch.test.venv", rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile.absolutePath)
}
