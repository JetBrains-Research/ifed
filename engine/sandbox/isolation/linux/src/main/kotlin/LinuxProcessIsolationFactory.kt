package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import kotlin.io.path.exists
import kotlin.io.path.readText

class LinuxProcessIsolationFactory(
  private val config: IsolationConfig,
) : ProcessIsolationFactory {
  @Volatile private var closed = false
  private val javaHome: Path = Path.of(System.getProperty("java.home"))
  private val systemReadablePaths: List<Path> = listOfNotNull(
    javaHome,
    Path.of("/lib").takeIf { it.exists() },
    Path.of("/lib64").takeIf { it.exists() },
    Path.of("/usr/lib").takeIf { it.exists() },
    Path.of("/usr/lib64").takeIf { it.exists() },
    Path.of("/etc/ld.so.cache").takeIf { it.exists() },
    Path.of("/etc/localtime").takeIf { it.exists() },
    Path.of("/usr/share/zoneinfo").takeIf { it.exists() },
  )

  /** Compiled once per factory; null if cc is unavailable or compilation fails. */
  private var seccompBuildDir: Path? = null
  private var seccompExec: Path? = null
  private var seccompInitialized = false

  /**
   * Detects the pre-delegated cgroup parent set up by the entrypoint script.
   * The entrypoint moves the process into an "init" child cgroup and enables
   * controllers on the parent. We detect this by checking if we're in a cgroup
   * named "init" and the parent has controllers delegated.
   */
  private var cgroupParent: Path? = null
  private var cgroupInitialized = false

  private fun getSeccompExec(): Path? = synchronized(this) {
    if (!seccompInitialized) {
      if (!closed) seccompExec = tryCompileSeccompHelper()
      seccompInitialized = true
    }
    seccompExec
  }

  /**
   * Returns the parent cgroup path under which per-worker cgroups can be created,
   * or null if cgroup delegation is unavailable.
   */
  private fun getCgroupParent(): Path? = synchronized(this) {
    if (!cgroupInitialized) {
      if (!closed) cgroupParent = detectDelegatedCgroupParent()
      cgroupInitialized = true
    }
    cgroupParent
  }

  override fun create(workerId: String): ProcessIsolation {
    val paths = WorkerPaths(workerId)
    val rootDir = paths.workDir.resolve("root")
    val workerConfig = config.copy(
      readablePaths = systemReadablePaths + config.readablePaths + listOf(paths.inputDir, paths.libDir),
      writablePaths = config.writablePaths + listOf(paths.outputDir, paths.socketDir, paths.tmpDir),
      executablePaths = config.executablePaths + listOf(javaHome.resolve("bin/java")),
    )

    return LinuxProcessIsolation(
      config = workerConfig,
      javaHome = javaHome,
      tmpDir = paths.tmpDir,
      rootDir = rootDir,
      seccompExec = getSeccompExec(),
      workerId = workerId,
      cgroupParent = getCgroupParent(),
    )
  }

  override fun close() {
    synchronized(this) {
      closed = true
      seccompBuildDir?.let { dir ->
        dir.toFile().deleteRecursively()
        seccompBuildDir = null
      }
    }
  }

  /**
   * Detects the pre-delegated cgroup parent set up by the container entrypoint script.
   * The entrypoint creates an "init" child cgroup, moves all processes there, and
   * enables controllers on the parent via subtree_control.
   *
   * If the current process lives in ".../init", the parent is one level up.
   * Otherwise, the current cgroup itself is checked for delegation.
   */
  private fun detectDelegatedCgroupParent(): Path? {
    try {
      val cgroupFile = Path.of("/proc/self/cgroup")
      if (!cgroupFile.exists()) return null
      val line = cgroupFile.readText().lines().firstOrNull { it.startsWith("0::") } ?: return null
      val relativePath = line.removePrefix("0::")
      val selfCgroup = Path.of("/sys/fs/cgroup").resolve(relativePath.trimStart('/'))
      if (!selfCgroup.exists()) return null

      // Check if entrypoint set up delegation: we should be in ".../init"
      // and the parent should have subtree_control with our controllers
      val parent = if (selfCgroup.fileName.toString() == "init") {
        selfCgroup.parent
      } else {
        selfCgroup
      }
      if (parent == null) return null

      val subtreeControl = parent.resolve("cgroup.subtree_control")
      if (!subtreeControl.exists()) return null
      val controllers = subtreeControl.readText().trim().split(" ").toSet()
      if (!controllers.containsAll(listOf("memory", "cpu", "pids"))) {
        log.debug("Cgroup controllers not delegated at {} (enabled={})", parent, controllers)
        return null
      }

      log.info("Detected delegated cgroup parent at {}", parent)
      return parent
    } catch (e: Exception) {
      log.debug("Could not detect delegated cgroup parent", e)
      return null
    }
  }

  private fun tryCompileSeccompHelper(): Path? {
    if (closed) return null
    val buildDir = Files.createTempDirectory("ifed-seccomp")
    seccompBuildDir = buildDir
    val srcPath = buildDir.resolve("seccomp-exec.c")
    val binPath = buildDir.resolve("seccomp-exec")
    try {
      val source = LinuxProcessIsolationFactory::class.java.getResourceAsStream("/seccomp-exec.c")
      if (source == null) {
        log.warn("seccomp-exec.c not found on classpath; running without capability drops and syscall filtering")
        return null
      }
      source.use { Files.copy(it, srcPath) }
      val process = ProcessBuilder("cc", "-O2", "-o", binPath.toString(), srcPath.toString())
        .redirectErrorStream(true)
        .start()
      val compilerOutput = process.inputStream.bufferedReader().readText()
      val finished = process.waitFor(10, TimeUnit.SECONDS)
      if (!finished) {
        process.destroyForcibly()
        log.warn("Seccomp helper compilation timed out; running without capability drops and syscall filtering")
        return null
      }
      if (process.exitValue() != 0) {
        log.warn("Seccomp helper compilation failed (exit {}): {}", process.exitValue(), compilerOutput)
        return null
      }
      Files.setPosixFilePermissions(binPath, PosixFilePermissions.fromString("rwx------"))
      log.info("Seccomp helper compiled successfully at {}", binPath)
      return binPath
    } catch (e: Exception) {
      log.warn("Seccomp helper compilation failed; running without capability drops and syscall filtering", e)
      return null
    } finally {
      Files.deleteIfExists(srcPath)
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(LinuxProcessIsolationFactory::class.java)
  }
}
