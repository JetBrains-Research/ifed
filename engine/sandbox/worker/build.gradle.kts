plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:transport"))
  implementation(project(":engine:server:kotlin"))
  implementation(project(":engine:server:tff"))
  implementation(platform(libs.grpcBom))
  implementation(libs.bundles.protobuf)
  implementation(libs.grpcNetty)
  implementation(libs.logbackClassic)
  implementation(libs.kotlinxCli)
}

val main = "SandboxWorkerKt"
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
