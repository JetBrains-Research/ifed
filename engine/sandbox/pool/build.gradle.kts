plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

val workerJar by configurations.creating {
  isCanBeResolved = true
  isCanBeConsumed = false
}

dependencies {
  workerJar(project(path = ":engine:sandbox:server:service", configuration = "shadow"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:common"))
  implementation(project(":engine:sandbox:isolation:api"))
  implementation(libs.kotlinxCoroutines)
  implementation(libs.kotlinxSerializationProto)
  implementation(platform(libs.grpcBom))
  implementation(libs.grpcKotlinStub)
  implementation(libs.logbackClassic)
  implementation(libs.grpcNetty)
  implementation(libs.grpcProtobuf)

  testImplementation(kotlin("test"))
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.protobuf)
  testImplementation(project(":engine:sandbox:worker"))
}

tasks.processResources {
  from(workerJar) {
    into("embedded")
    rename { "worker.jar" }
  }
}
