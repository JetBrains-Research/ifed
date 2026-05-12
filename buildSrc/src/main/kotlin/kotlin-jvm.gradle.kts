package buildsrc.convention

import buildsrc.convention.TestOutputState
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestResult
import org.gradle.jvm.tasks.Jar
import org.gradle.kotlin.dsl.KotlinClosure2
import java.io.File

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
    // Three mutually-exclusive modes controlled by `-Pbig` / `-Pperformance`:
    //   default        fast unit + light integration (no big, no performance)
    //   -Pbig          ONLY @Tag("big") tests (Testcontainers, CLI E2E, dockerized)
    //   -Pperformance  ONLY @Tag("performance") tests (micro-benchmarks)
    // See `docs/dev/testing.md` for the catalog.
    when {
      project.hasProperty("big") -> includeTags("big")
      project.hasProperty("performance") -> includeTags("performance")
      else -> { excludeTags("big"); excludeTags("performance") }
    }
  }

  // Suppress Gradle's default per-event logging — we print our own table below.
  testLogging {
    events = setOf()
    showStandardStreams = false
  }

  // Fail fast within a single test task: stop on the first test failure.
  failFast = true

  val taskPath = path
  TestOutputState.setLogger(logger)

  afterTest(
    KotlinClosure2<TestDescriptor, TestResult, Unit>({ descriptor, result ->
      val cls = descriptor.className?.substringAfterLast('.') ?: "?"
      val display = descriptor.displayName.takeIf { it.isNotBlank() } ?: descriptor.name

      // Track this class as running (first test triggers the add).
      TestOutputState.classStarted(cls)

      // Update counters.
      when (result.resultType) {
        TestResult.ResultType.SUCCESS -> TestOutputState.recordPass()
        TestResult.ResultType.FAILURE -> TestOutputState.recordFail()
        TestResult.ResultType.SKIPPED -> TestOutputState.recordSkip()
        else -> {}
      }

      // On failure: print details immediately above the progress bar.
      if (result.resultType == TestResult.ResultType.FAILURE) {
        val failure = TestOutputState.Failure("$cls::$display", result.exceptions.firstOrNull())
        TestOutputState.addFailure(taskPath, failure)
        TestOutputState.printFailure(failure)
      }

      TestOutputState.updateProgress()
    })
  )

  afterSuite(
    KotlinClosure2<TestDescriptor, TestResult, Unit>({ descriptor, result ->
      // Class-level: remove from "running" display.
      if (descriptor.parent != null) {
        val className = descriptor.displayName.takeIf { it.isNotBlank() } ?: descriptor.name
        TestOutputState.classFinished(className)
        TestOutputState.updateProgress()
        return@KotlinClosure2
      }

      // Root: emit ##STATS for awk, update module count.
      TestOutputState.moduleCompleted()
      TestOutputState.updateProgress()
      val total = result.testCount
      val pass = result.successfulTestCount
      val fail = result.failedTestCount
      val skip = result.skippedTestCount

      TestOutputState.drainFailures(taskPath)

      if (total > 0L) {
        // Emit ##STATS on its own clean line via System.out (same stream as progress).
        // Clear the progress bar first, print stats, then redraw progress.
        TestOutputState.emitStats(total, pass, fail, skip)
      }
    })
  )
}
