import com.google.protobuf.gradle.id

plugins {
    // Apply the shared build logic from a convention plugin.
    // The shared code is located in `buildSrc/src/main/kotlin/kotlin-jvm.gradle.kts`.
    id("buildsrc.convention.kotlin-jvm")

    // Apply the Application plugin to add support for building an executable JVM application.
    application
    alias(libs.plugins.kotlinPluginSerialization)
    alias(libs.plugins.protobuf)
    alias(libs.plugins.shadowJar)
}

dependencies {
    implementation(libs.bundles.ktorServer)
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(libs.bundles.protobuf)
    implementation(libs.gcloudPubSub)
    implementation(project(":common"))
    implementation(project(":pubsub"))
    implementation(project(":pubsub:gcp"))
    implementation(project(":aggregator:engine"))
    implementation(project(":aggregator:engine:json"))

    testImplementation(project(":pubsub:gcp:init"))
    testImplementation(platform(libs.junitBom))
    testImplementation(libs.junitJupiter)
    testImplementation(libs.kotlinCoroutinesTest)
    testImplementation(libs.bundles.testcontainers)
    testRuntimeOnly(libs.junitPlatformLauncher)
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

val main = "org.jetbrains.ifed.aggregator.MainKt"
application {
    mainClass.set(main)
}

tasks.shadowJar {
    archiveClassifier.set("all")
    manifest {
        attributes(mapOf("Main-Class" to main))
    }
}

tasks.test {
    systemProperty("projectDir", project.projectDir.absolutePath)
    useJUnitPlatform()
}
