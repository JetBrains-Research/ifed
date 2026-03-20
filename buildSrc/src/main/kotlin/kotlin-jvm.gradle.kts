package buildsrc.convention

import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.jvm.tasks.Jar

plugins {
  kotlin("jvm")
  id("org.jetbrains.kotlin.plugin.noarg")
}

group = "org.jetbrains.ifed"
version = "1.0.26"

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
group = if (subGroup.isNotEmpty()) "org.jetbrains.ifed.$subGroup" else "org.jetbrains.ifed"
val uniqueName = path.substring(1).replace(":", "-")

// Ensure unique artifact (JAR) names across all subprojects to avoid collisions in distributions
// like Application's lib/ where all runtime JARs are flattened. We derive the archive base name
// from the Gradle path (":" -> "-") so that, e.g., ":driver:server" becomes "driver-server".
// This resolves duplicate filenames such as "server-1.0.0.jar" that previously collided.
tasks.withType<Jar>().configureEach {
  archiveBaseName.set(uniqueName.ifEmpty { rootProject.name })
}

noArg {
  annotation("org.jetbrains.ifed.common.std.NoArg")
}

// Shared service to limit concurrent Docker-heavy test tasks (see DockerTestLimitService).
// Modules with integration tests that spin up Docker containers should opt in via:
//   tasks.test { usesService(dockerTestLimit) }
val dockerTestLimit = gradle.sharedServices.registerIfAbsent(
  "dockerTestLimit", DockerTestLimitService::class
) {
  maxParallelUsages.set(1)
}

// Shared PyTorch venv setup task. Modules with pytorch tests opt in via:
//   tasks.test { dependsOn(setupPytorchVenv) }
// The system property "pytorch.test.venv" is set automatically for all test tasks.
val pytorchTestVenvDir = rootProject.layout.buildDirectory.dir("pytorch-test-venv")
tasks.register<SetupPytorchVenv>("setupPytorchVenv") {
  venvDir = pytorchTestVenvDir
}

tasks.withType<Test>().configureEach {
  systemProperty("testcontainers.reuse.enable", "true")
  useJUnitPlatform {
    if (!project.hasProperty("include.performance")) {
      excludeTags("performance")
    }
  }
  testLogging {
    events(
      TestLogEvent.FAILED,
      TestLogEvent.PASSED,
      TestLogEvent.SKIPPED
    )
  }
}
