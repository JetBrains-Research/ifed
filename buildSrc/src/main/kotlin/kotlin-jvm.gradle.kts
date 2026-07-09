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
  add("implementation", platform("io.micrometer:micrometer-bom:1.13.6"))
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

// Modules read these to skip heavy test prerequisites for the light tiers (see test.sh).
val ifedTier = project.findProperty("ifed.tier") as? String
// venv = server-side PyTorch + plan compilation; native libtorch = agent-side PyTorch (incl. --medium's diagnostic).
project.extensions.extraProperties["ifedTierNeedsVenv"] = ifedTier !in setOf("tiny", "medium")
project.extensions.extraProperties["ifedTierNeedsNative"] = ifedTier !in setOf("tiny", "huge")
// meter venv (trackio) is only exercised by the huge-tier @Tag("trackio") test
project.extensions.extraProperties["ifedTierNeedsMeterVenv"] = ifedTier == "huge"

tasks.withType<Test>().configureEach {
  systemProperty("testcontainers.reuse.enable", "true")
  useJUnitPlatform {
    // Heaviness tiers (see test.sh). Exclusive: each -Pifed.tier value selects ONLY its own set.
    // Tag the COST, not the test: untagged == no heavy prerequisite (pure unit + light I/O) -> tiny.
    //   untagged -> tiny    : no venv, no libtorch, no Docker, no subprocess
    //   pytorch  -> small   : needs the uv venv and/or libtorch native bridge
    //   sandbox  -> medium  : spawns real worker processes / OS isolation
    //   slow     -> big     : full-CLI end-to-end
    //   docker/trackio -> huge : Testcontainers (Temporal/GCS); trackio = meter venv + network + python
    when (project.findProperty("ifed.tier") as? String) {
      "tiny" -> includeTags("!pytorch & !sandbox & !slow & !docker & !trackio")
      "small" -> includeTags("pytorch")
      "medium" -> includeTags("sandbox")
      "big" -> includeTags("slow")
      "huge" -> includeTags("docker | trackio")
      else -> excludeTags("docker", "slow", "trackio") // bare `./gradlew test`: everything but Docker + slow CLI + trackio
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
