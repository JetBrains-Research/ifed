package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

/**
 * Runs [LinuxProcessIsolationTest] inside a privileged Linux container so that
 * the full Linux namespace isolation tests can execute on macOS dev machines.
 *
 * The container bind-mounts the project and Gradle cache directories (read-only),
 * then uses [LinuxTestRunner] to execute the JUnit suite in-process.
 */
@EnabledOnOs(OS.MAC)
@Testcontainers
@Tag("docker")
class LinuxOnMacOsProcessIsolationTest {

  companion object {
    private val projectRoot: String = findProjectRoot()
    private val gradleHome: String = "${System.getProperty("user.home")}/.gradle"

    // WARNING: privileged mode grants the container full access to the host's
    // devices and disables most security isolation. It is required here so that
    // the sandbox can create user/mount/PID/network namespaces, but must NOT be
    // used in production.
    @Container
    @JvmStatic
    val container: GenericContainer<*> = GenericContainer(DockerImageName.parse("eclipse-temurin:17-jdk-noble"))
      .withPrivilegedMode(true)
      .withFileSystemBind(projectRoot, "/project", BindMode.READ_ONLY)
      .withFileSystemBind(gradleHome, "/gradle", BindMode.READ_ONLY)
      .withCommand("sleep", "infinity")

    @BeforeAll
    @JvmStatic
    fun installDependencies() {
      // The sandbox script requires mount/umount/unshare/pivot_root from util-linux
      // and a C compiler (cc/gcc) for the seccomp helper
      val probe = container.execInContainer("sh", "-c", "command -v unshare && command -v pivot_root && command -v cc")
      if (probe.exitCode != 0) {
        container.execInContainer("apt-get", "update", "-qq")
        val install = container.execInContainer("apt-get", "install", "-y", "-qq", "util-linux", "gcc", "libc6-dev")
        check(install.exitCode == 0) { "Failed to install dependencies: ${install.stderr}" }
      }
    }

    private fun findProjectRoot(): String {
      var dir = Path.of("").toAbsolutePath()
      while (dir.parent != null) {
        if (Files.exists(dir.resolve("settings.gradle.kts"))) return dir.toString()
        dir = dir.parent
      }
      error("Cannot find project root (settings.gradle.kts)")
    }
  }

  @Test
  fun allLinuxIsolationTestsPass() {
    val hostCp = System.getProperty("java.class.path")
    val containerCp = remapClasspath(hostCp)

    val result = container.execInContainer(
      "java", "-cp", containerCp,
      "org.jetbrains.ifed.engine.sandbox.isolation.linux.LinuxTestRunner"
    )

    println(result.stdout)
    if (result.stderr.isNotBlank()) System.err.println(result.stderr)
    assertEquals(
      0,
      result.exitCode,
      "Linux isolation tests failed inside container:\n${result.stdout}\n${result.stderr}"
    )
  }

  private fun remapClasspath(hostCp: String): String {
    return hostCp.split(File.pathSeparator).filter { entry ->
      File(entry).exists()
    }.joinToString(":") { entry -> // Always ":" — the classpath targets a Linux container
      when {
        entry.startsWith(projectRoot) -> entry.replace(projectRoot, "/project")
        entry.startsWith(gradleHome) -> entry.replace(gradleHome, "/gradle")
        else -> entry
      }
    }
  }
}
