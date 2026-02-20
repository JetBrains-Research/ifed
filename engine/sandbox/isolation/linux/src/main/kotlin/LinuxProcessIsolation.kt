package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class LinuxProcessIsolation(
  private val config: IsolationConfig,
  private val javaHome: Path,
  private val tmpDir: Path,
  private val rootDir: Path,
  private val seccompExec: Path?,
  private val workerId: String,
) : ProcessIsolation {
  private val scriptPath = tmpDir.resolve("sandbox.sh")
  private var cgroupPath: Path? = null

  override fun setup() {
    val cloneFile = Path.of("/proc/sys/kernel/unprivileged_userns_clone")
    if (cloneFile.exists()) {
      val value = cloneFile.readText().trim()
      require(value == "1") {
        "Unprivileged user namespaces are disabled. Enable with: sysctl kernel.unprivileged_userns_clone=1"
      }
    }
    // Copy seccomp binary into tmpDir (which is bind-mounted into the sandbox)
    // so it remains accessible after pivot_root detaches the old root.
    val localSeccomp = seccompExec?.let { src ->
      val dst = tmpDir.resolve("seccomp-exec")
      Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING)
      Files.setPosixFilePermissions(dst, PosixFilePermissions.fromString("rwx------"))
      dst
    }
    cgroupPath = tryCreateCgroup()
    scriptPath.writeText(
      SandboxScript.generate(
        config, rootDir, javaHome.resolve("bin/java"), localSeccomp, setOf(tmpDir),
        cgroupPath = cgroupPath?.toString(),
      )
    )
    Files.setPosixFilePermissions(scriptPath, PosixFilePermissions.fromString("rwx------"))
  }

  override fun java(args: List<String>) = listOf(
    "/bin/sh", scriptPath.toString(),
    "-Xmx${config.memoryLimitMb}m",
    "-XX:ActiveProcessorCount=${config.cpuLimit}",
    "-Djava.io.tmpdir=$tmpDir"
  ) + args

  override fun close() {
    cgroupPath?.let { path ->
      try {
        Files.deleteIfExists(path)
      } catch (e: Exception) {
        logger.log(Level.WARNING, "Failed to remove cgroup directory: $path", e)
      }
      cgroupPath = null
    }
  }

  /**
   * Attempts to create a cgroup v2 scope for this worker with memory, CPU,
   * and PID limits.  Returns the cgroup path on success, null on failure
   * (graceful fallback to JVM-only limits).
   */
  private fun tryCreateCgroup(): Path? {
    try {
      val controllersFile = Path.of("/sys/fs/cgroup/cgroup.controllers")
      if (!controllersFile.exists()) {
        logger.fine("cgroup v2 not available; using JVM-only resource limits")
        return null
      }
      val parentCgroup = detectParentCgroup() ?: return null
      val cgroupDir = parentCgroup.resolve("ifed-worker-$workerId")
      Files.createDirectories(cgroupDir)

      // Enable controllers on the parent (idempotent)
      val subtreeControl = parentCgroup.resolve("cgroup.subtree_control")
      try {
        subtreeControl.writeText("+memory +cpu +pids")
      } catch (e: Exception) {
        logger.log(Level.FINE, "Failed to enable cgroup controllers on $parentCgroup", e)
        cgroupDir.toFile().delete()
        return null
      }

      // Set memory limit
      val memoryBytes = config.memoryLimitMb.toLong() * 1024 * 1024
      cgroupDir.resolve("memory.max").writeText(memoryBytes.toString())

      // Set CPU limit: cpuLimit cores = (cpuLimit * 100000) per 100000us period
      val cpuQuotaUs = config.cpuLimit.toLong() * 100_000
      cgroupDir.resolve("cpu.max").writeText("$cpuQuotaUs 100000")

      // Set PID limit (if configured)
      if (config.pidsLimit > 0) {
        cgroupDir.resolve("pids.max").writeText(config.pidsLimit.toString())
      }

      logger.info("Created cgroup at $cgroupDir (memory=${config.memoryLimitMb}MB, cpu=${config.cpuLimit}, pids=${config.pidsLimit})")
      return cgroupDir
    } catch (e: Exception) {
      logger.log(Level.WARNING, "Failed to create cgroup; using JVM-only resource limits", e)
      return null
    }
  }

  /** Reads /proc/self/cgroup to find this process's cgroup v2 path. */
  private fun detectParentCgroup(): Path? {
    val cgroupFile = Path.of("/proc/self/cgroup")
    if (!cgroupFile.exists()) return null
    // cgroup v2 format: "0::/relative/path"
    val line = cgroupFile.readText().lines().firstOrNull { it.startsWith("0::") } ?: return null
    val relativePath = line.removePrefix("0::")
    val cgroupDir = Path.of("/sys/fs/cgroup").resolve(relativePath.trimStart('/'))
    return cgroupDir.takeIf { it.exists() }
  }

  companion object {
    private val logger = Logger.getLogger(LinuxProcessIsolation::class.java.name)
  }
}
