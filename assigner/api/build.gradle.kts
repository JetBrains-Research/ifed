import com.google.protobuf.gradle.id

plugins {
    id("buildsrc.convention.kotlin-jvm")
    alias(libs.plugins.protobuf)
    id("idea")
}

dependencies {
    api(libs.bundles.protobuf)
    implementation(libs.bundles.kotlinxEcosystem)
    api(libs.temporal)
    api(project(":artifactStorage:api"))
    api(project(":driver:api"))

    api(libs.commonProtos)
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}"
    }
    plugins {
        id("grpckt") {
            artifact = "io.grpc:protoc-gen-grpc-kotlin:${libs.versions.grpcKotlin.get()}:jdk8@jar"
        }
    }
    generateProtoTasks {
        all().forEach { task ->
            task.plugins {
                id("grpckt")
            }
            task.builtins {
                id("kotlin")
            }
        }
    }
}

idea {
    module {
        sourceDirs.addAll(files("${layout.buildDirectory}/extracted-include-protos/main"))
        generatedSourceDirs.addAll(files("${layout.buildDirectory}/generated/source/proto/main"))
    }
}