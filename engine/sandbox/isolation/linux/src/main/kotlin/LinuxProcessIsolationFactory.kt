package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.common.WorkerPaths
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.io.path.exists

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

  private fun getSeccompExec(): Path? = synchronized(this) {
    if (!seccompInitialized) {
      if (!closed) seccompExec = tryCompileSeccompHelper()
      seccompInitialized = true
    }
    seccompExec
  }

  override fun create(workerId: String): ProcessIsolation {
    val paths = WorkerPaths(workerId)
    val rootDir = paths.workDir.resolve("root")
    val workerConfig = config.copy(
      readablePaths = systemReadablePaths + config.readablePaths + listOf(paths.inputDir),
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

  private fun tryCompileSeccompHelper(): Path? {
    if (closed) return null
    val buildDir = Files.createTempDirectory("ifed-seccomp")
    seccompBuildDir = buildDir
    val srcPath = buildDir.resolve("seccomp-exec.c")
    val binPath = buildDir.resolve("seccomp-exec")
    try {
      val source = LinuxProcessIsolationFactory::class.java.getResourceAsStream("/seccomp-exec.c")
      if (source == null) {
        logger.warning("seccomp-exec.c not found on classpath; running without capability drops and syscall filtering")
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
        logger.warning("Seccomp helper compilation timed out; running without capability drops and syscall filtering")
        return null
      }
      if (process.exitValue() != 0) {
        logger.warning("Seccomp helper compilation failed (exit ${process.exitValue()}): $compilerOutput")
        return null
      }
      Files.setPosixFilePermissions(binPath, PosixFilePermissions.fromString("rwx------"))
      logger.info("Seccomp helper compiled successfully at $binPath")
      return binPath
    } catch (e: Exception) {
      logger.log(Level.WARNING, "Seccomp helper compilation failed; running without capability drops and syscall filtering", e)
      return null
    } finally {
      Files.deleteIfExists(srcPath)
    }
  }

  companion object {
    private val logger = Logger.getLogger(LinuxProcessIsolationFactory::class.java.name)
  }
}
