plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:serverSide:kotlin"))
  implementation(project(":engine:serverSide:tff"))
  implementation(platform(libs.grpcBom))
  implementation(libs.bundles.protobuf)
  implementation("io.grpc:grpc-netty-shaded")
  implementation(libs.logbackClassic)
  implementation(libs.kotlinxCli)
}

val main = "org.jetbrains.ifed.sandbox.worker.SandboxWorkerKt"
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
