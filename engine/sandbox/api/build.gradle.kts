import com.google.protobuf.gradle.id

plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.protobuf)
}

dependencies {
  api(project(":engine:api:common"))
  api(project(":engine:api:server"))
  implementation(platform(libs.grpcBom))
  implementation(libs.bundles.protobuf)
  implementation(libs.grpcProtobuf)
  implementation(libs.grpcStub)
  implementation(libs.kotlinxCoroutines)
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
