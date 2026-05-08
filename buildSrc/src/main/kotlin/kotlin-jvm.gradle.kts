package buildsrc.convention

import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.jvm.tasks.Jar

plugins {
  kotlin("jvm")
  id("org.jetbrains.kotlin.plugin.noarg")
}

group = "org.jetbrains.ifed"
version = "1.0.2"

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

tasks.withType<Test>().configureEach {
  systemProperty("testcontainers.reuse.enable", "true")
  useJUnitPlatform {
    // Two opt-in test buckets, both excluded from the default run:
    //   - "big"         slow correctness tests (CLI end-to-end, dockerized isolation).
    //                   Enable with `-Pbig`. Helper: `./test-big.sh`.
    //   - "performance" micro-benchmarks that print timings rather than assert
    //                   correctness. Enable with `-Pperformance`. Helper: `./test-perf.sh`.
    // See `docs/dev/testing.md` for the catalog and rationale.
    if (!project.hasProperty("big")) {
      excludeTags("big")
    }
    if (!project.hasProperty("performance")) {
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
