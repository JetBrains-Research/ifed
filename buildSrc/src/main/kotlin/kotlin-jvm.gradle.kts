package buildsrc.convention

import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
    kotlin("jvm")
}

group = "org.jetbrains.ifed"
version = "1.0.0"

kotlin {
    jvmToolchain(17)
}

repositories {
    mavenCentral()
    maven {
        url = uri("https://packages.jetbrains.team/maven/p/fed/maven")
    }
}

// Centralize gRPC version alignment for all modules applying this convention plugin.
// This imports io.grpc:grpc-bom as an implementation platform, ensuring consistent
// versions of all io.grpc artifacts pulled transitively (e.g., via Temporal SDK).
dependencies {
    // Using explicit coordinate here because version catalogs are not accessible in buildSrc precompiled plugins
    add("implementation", platform("io.grpc:grpc-bom:1.65.1"))
}

/// Workaround for old-known Gradle bug with cyclic dependencies with the same-named modules:
// @see https://github.com/gradle/gradle/issues/847#issuecomment-1159365667
val subGroup = path.substring(1).replace(":", ".")
if (subGroup.isNotEmpty()) {
    group = "${rootProject.group}.${subGroup}"
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events(
            TestLogEvent.FAILED,
            TestLogEvent.PASSED,
            TestLogEvent.SKIPPED
        )
    }
}
