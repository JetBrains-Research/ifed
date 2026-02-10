plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:server:kotlin"))
  implementation(project(":engine:server:tff"))
  implementation(platform(libs.grpcBom))
  implementation(libs.bundles.protobuf)
  implementation("io.grpc:grpc-netty")
  implementation(variantOf(libs.nettyKqueueOsxX86) { classifier("osx-x86_64") })
  implementation(variantOf(libs.nettyKqueueOsxAarch64) { classifier("osx-aarch_64") })
  implementation(variantOf(libs.nettyEpollLinuxX86) { classifier("linux-x86_64") })
  implementation(variantOf(libs.nettyEpollLinuxAarch64) { classifier("linux-aarch_64") })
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
