package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readText

class LinuxProcessIsolationFactory(
  private val config: IsolationConfig,
) : ProcessIsolationFactory {
  @Volatile
  private var closed = false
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
    Path.of("/proc/cpuinfo").takeIf { it.exists() },
  )

  private var seccompDir: Path? = null
  private lateinit var seccompExec: Path
  private var seccompInitialized = false

  /**
   * Detects the pre-delegated cgroup parent set up by the entrypoint script.
   * The entrypoint moves the process into an "init" child cgroup and enables
   * controllers on the parent. We detect this by checking if we're in a cgroup
   * named "init" and the parent has controllers delegated.
   */
  private var cgroupParent: Path? = null
  private var cgroupInitialized = false

  private fun getSeccompExec(): Path = synchronized(this) {
    if (!seccompInitialized) {
      check(!closed) { "Factory is closed" }
      seccompExec = extractSeccompHelper()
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
    val workerConfig = config.forWorker(
      javaHome = javaHome,
      systemReadablePaths = systemReadablePaths,
      inputDir = paths.inputDir,
      libDir = paths.libDir,
      outputDir = paths.outputDir,
      socketDir = paths.socketDir,
      tmpDir = paths.tmpDir,
      envDir = paths.envDir,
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
      seccompDir?.let { dir ->
        deleteRecursivelyNoFollow(dir)
        seccompDir = null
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
      if (!cgroupFile.exists()) {
        log.debug("Cgroup file not found at {}", cgroupFile)
        return null
      }

      val line = cgroupFile.readText().lines().firstOrNull { it.startsWith("0::") }
      if (line == null) {
        log.debug("No delegated cgroup found in {}", cgroupFile)
        return null
      }

      val relativePath = line.removePrefix("0::")
      val selfCgroup = Path.of("/sys/fs/cgroup").resolve(relativePath.trimStart('/'))
      if (!selfCgroup.exists()) {
        log.debug("Cgroup directory not found at {}", selfCgroup)
        return null
      }

      // Check if entrypoint set up delegation: we should be in ".../init"
      // and the parent should have subtree_control with our controllers
      val parent = if (selfCgroup.fileName.toString() == "init") {
        selfCgroup.parent
      } else {
        selfCgroup
      }
      if (parent == null) {
        log.debug("Could not detect delegated cgroup parent")
        return null
      }

      val workersDir = parent.resolve("workers")
      if (!workersDir.exists()) {
        log.debug("Cgroup workers directory not found at {}", workersDir)
        return null
      }

      val subtreeControl = workersDir.resolve("cgroup.subtree_control")
      if (!subtreeControl.exists()) {
        log.debug("Cgroup subtree_control not found at {}", subtreeControl)
        return null
      }

      val controllers = subtreeControl.readText().trim().split(" ").toSet()
      if (!controllers.containsAll(listOf("memory", "cpu", "pids"))) {
        log.debug("Cgroup controllers not delegated at {} (enabled={})", workersDir, controllers)
        return null
      }

      log.info("Detected delegated cgroup parent at {}", workersDir)
      return workersDir
    } catch (e: Exception) {
      log.debug("Could not detect delegated cgroup parent", e)
      return null
    }
  }

  private fun extractSeccompHelper(): Path {
    val arch = when (val raw = System.getProperty("os.arch")) {
      "amd64", "x86_64" -> "x86_64"
      "aarch64" -> "aarch64"
      else -> error("Unsupported architecture: $raw")
    }
    val resourceName = "/seccomp-exec-$arch"
    val dir = Files.createTempDirectory("ifed-seccomp")
    seccompDir = dir
    val binPath = dir.resolve("seccomp-exec")
    val stream = LinuxProcessIsolationFactory::class.java.getResourceAsStream(resourceName)
      ?: error("$resourceName not found on classpath; run the compileSeccomp Gradle task")
    stream.use { Files.copy(it, binPath) }
    Files.setPosixFilePermissions(binPath, PosixFilePermissions.fromString("rwx------"))
    log.info("Extracted seccomp helper for {} to {}", arch, binPath)
    return binPath
  }

  companion object {
    private val log = LoggerFactory.getLogger(LinuxProcessIsolationFactory::class.java)
  }
}
