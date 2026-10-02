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
  private val seccompExec: Path,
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
    val localSeccomp = tmpDir.resolve("seccomp-exec")
    Files.copy(seccompExec, localSeccomp, StandardCopyOption.REPLACE_EXISTING)
    Files.setPosixFilePermissions(localSeccomp, PosixFilePermissions.fromString("rwx------"))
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
  ) + config.jvmResourceFlags(tmpDir, memoryLimitEnforced = cgroupPath != null) + args

  override fun oomKillCount(): Long? = try {
    cgroupPath?.let { path ->
      val local = path.resolve("memory.events.local")
      val events = if (local.exists()) local else path.resolve("memory.events")
      events.readText().lineSequence().map { it.trim().split(Regex("\\s+")) }
        .firstOrNull { it.size == 2 && it[0] == "oom_kill" }?.get(1)?.toLongOrNull()?.takeIf { it >= 0 }
    }
  } catch (_: Exception) {
    null
  }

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

  private fun tryCreateCgroup(): Path? {
    val parent = cgroupParent
    if (parent == null) {
      log.warn("No delegated cgroup parent, using JVM-only resource limits")
      return null
    }

    // Delegation was detected, so a failure here must propagate rather than degrade to pod-only limits.
    val cgroupDir = parent.resolve("ifed-worker-$workerId")
    Files.createDirectories(cgroupDir)
    cgroupPath = cgroupDir

    val memoryBytes = config.memoryLimitMb.toLong() * 1024 * 1024
    cgroupDir.resolve("memory.max").writeText(memoryBytes.toString())
    cgroupDir.resolve("memory.oom.group").writeText("1")
    val cpuQuotaUs = config.cpuLimit.toLong() * 100_000
    cgroupDir.resolve("cpu.max").writeText("$cpuQuotaUs 100000")
    if (config.pidsLimit > 0) {
      cgroupDir.resolve("pids.max").writeText(config.pidsLimit.toString())
    }

    log.info(
      "Created cgroup at {} (memory={}MB, cpu={}, pids={})",
      cgroupDir,
      config.memoryLimitMb,
      config.cpuLimit,
      config.pidsLimit
    )
    return cgroupDir
  }

  companion object {
    private val log = LoggerFactory.getLogger(LinuxProcessIsolation::class.java)
  }
}
