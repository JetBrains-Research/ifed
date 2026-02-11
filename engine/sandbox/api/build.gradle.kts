import com.google.protobuf.gradle.id

plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.protobuf)
}

dependencies {
  api(project(":engine:api"))
  implementation(platform(libs.grpcBom))
  implementation(libs.bundles.protobuf)
  implementation("io.grpc:grpc-protobuf")
  implementation("io.grpc:grpc-stub")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
}

protobuf {
  protoc {
    artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}"
  }
  plugins {
    id("grpc") {
      artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpcBom.get()}"
    }
    id("grpckt") {
      artifact = "io.grpc:protoc-gen-grpc-kotlin:${libs.versions.grpcKotlin.get()}:jdk8@jar"
    }
  }
  generateProtoTasks {
    ofSourceSet("main").forEach {
      it.plugins {
        id("grpc") {}
        id("grpckt") {}
      }
      it.builtins {
        id("kotlin") {}
      }
    }
  }
}
