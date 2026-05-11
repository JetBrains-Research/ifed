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

  // Custom output: rows buffered per-class, emitted as a single block when the
  // task completes — grouped, deterministic, no interleaving. Goes via
  // logger.quiet so it survives Gradle's `--quiet` flag (which the test-*.sh
  // scripts pass to suppress task headers / lifecycle noise).
  // State lives in a JVM singleton (TestOutputState) because under the
  // configuration cache, afterTest and afterSuite closures may capture
  // distinct instances of any locally-declared mutable state.
  val taskPath = path
  val taskLogger = logger
  // Colors are added by the test-*.sh scripts via sed — gradle's --console=plain
  // (needed for clean pipe behavior) strips ANSI from logger output.

  afterTest(
    KotlinClosure2<TestDescriptor, TestResult, Unit>({ descriptor, result ->
      val cls = descriptor.className?.substringAfterLast('.') ?: "?"
      val display = descriptor.displayName.takeIf { it.isNotBlank() } ?: descriptor.name
      val durMs = result.endTime - result.startTime
      val status = when (result.resultType) {
        TestResult.ResultType.SUCCESS -> "PASS"
        TestResult.ResultType.FAILURE -> "FAIL"
        TestResult.ResultType.SKIPPED -> "SKIP"
        else -> "?   "
      }
      TestOutputState.addRow(taskPath, TestOutputState.Row(cls, display, status, durMs))
      TestOutputState.dot(when (result.resultType) {
        TestResult.ResultType.SUCCESS -> "."
        TestResult.ResultType.FAILURE -> "X"
        TestResult.ResultType.SKIPPED -> "s"
        else -> "?"
      })
      if (result.resultType == TestResult.ResultType.FAILURE) {
        TestOutputState.addFailure(
          taskPath,
          TestOutputState.Failure("$cls::$display", result.exceptions.firstOrNull())
        )
      }
    })
  )

  afterSuite(
    KotlinClosure2<TestDescriptor, TestResult, Unit>({ descriptor, result ->
      // --- Class-level suite: print one line per class LIVE as it finishes ---
      if (descriptor.parent != null) {
        val className = descriptor.displayName.takeIf { it.isNotBlank() } ?: descriptor.name
        val classRows = TestOutputState.drainClass(taskPath, className)
        if (classRows.isEmpty()) return@KotlinClosure2
        TestOutputState.markTaskStarted(taskPath)
        val f = classRows.count { it.status == "FAIL" }
        val s = classRows.count { it.status == "SKIP" }
        val ms = classRows.sumOf { it.durMs }
        val indicator = when {
          f > 0 -> "FAIL"
          s == classRows.size -> "SKIP"
          else -> "PASS"
        }
        val sec = ms / 1000.0
        taskLogger.quiet("  $indicator %6.1fs  %-50s %d tests".format(sec, className, classRows.size))
        return@KotlinClosure2
      }

      // --- Root suite: hidden stats for OVERALL + failures if any ---
      val failures = TestOutputState.drainFailures(taskPath)
      TestOutputState.drainRows(taskPath)
      val total = result.testCount
      val pass = result.successfulTestCount
      val fail = result.failedTestCount
      val skip = result.skippedTestCount

      if (total > 0L) {
        // Machine-readable line stripped by sed but captured by tee for awk OVERALL
        taskLogger.quiet("##STATS total=$total pass=$pass fail=$fail skip=$skip")
      }

      if (failures.isNotEmpty()) {
        val sb = StringBuilder()
        sb.appendLine("  Failures:")
        failures.forEach { failure ->
          sb.appendLine("    FAIL  ${failure.testName}")
          val ex = failure.exception
          if (ex != null) {
            (ex.message ?: ex.javaClass.simpleName).lines().forEach { ln ->
              sb.appendLine("        $ln")
            }
            ex.stackTrace.take(8).forEach { frame ->
              sb.appendLine("        at $frame")
            }
          }
        }
        taskLogger.quiet(sb.toString().trimEnd())
      }
    })
  )
}
