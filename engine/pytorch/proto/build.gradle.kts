plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.protobuf)
}

protobuf {
  protoc {
    artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}"
  }
  generateProtoTasks {
    ofSourceSet("main").forEach {
      it.builtins {
        create("kotlin")
      }
    }
  }
}

dependencies {
  api(libs.protobuf)
}
