package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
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
  private val cgroupParent: Path?,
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
        log.warn("Failed to remove cgroup directory: {}", path, e)
      }
      cgroupPath = null
    }
  }

  /**
   * Creates a per-worker cgroup under the delegated parent.
   * The parent's subtree_control is already configured by the factory.
   */
  private fun tryCreateCgroup(): Path? {
    val parent = cgroupParent ?: return null
    try {
      val cgroupDir = parent.resolve("ifed-worker-$workerId")
      Files.createDirectories(cgroupDir)

      val memoryBytes = config.memoryLimitMb.toLong() * 1024 * 1024
      cgroupDir.resolve("memory.max").writeText(memoryBytes.toString())
      val cpuQuotaUs = config.cpuLimit.toLong() * 100_000
      cgroupDir.resolve("cpu.max").writeText("$cpuQuotaUs 100000")
      if (config.pidsLimit > 0) {
        cgroupDir.resolve("pids.max").writeText(config.pidsLimit.toString())
      }

      log.info("Created cgroup at {} (memory={}MB, cpu={}, pids={})", cgroupDir, config.memoryLimitMb, config.cpuLimit, config.pidsLimit)
      return cgroupDir
    } catch (e: Exception) {
      log.warn("Failed to create worker cgroup; using JVM-only resource limits", e)
      return null
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(LinuxProcessIsolation::class.java)
  }
}
