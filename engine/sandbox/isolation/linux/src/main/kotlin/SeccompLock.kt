package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.common.OsPlatform
import org.slf4j.LoggerFactory
import java.nio.file.Files

/**
 * Installs a seccomp BPF filter that denies execve/execveat syscalls.
 * Must be called after the JVM has fully started (gRPC server is running)
 * so that no further process spawning is needed.
 *
 * The native library is extracted from the classpath and loaded at runtime.
 * This is a no-op on non-Linux platforms.
 */
object SeccompLock {
  private val log = LoggerFactory.getLogger(SeccompLock::class.java)

  private val loaded: Boolean by lazy {
    try {
      val arch = System.getProperty("os.arch") ?: "unknown"
      val libArch = when (arch) {
        "amd64", "x86_64" -> "x86_64"
        "aarch64" -> "aarch64"
        else -> {
          log.warn("Unsupported architecture for seccomp-lock: $arch")
          return@lazy false
        }
      }
      val resourcePath = "/libseccomp_lock-$libArch.so"
      val stream = SeccompLock::class.java.getResourceAsStream(resourcePath)
      if (stream == null) {
        log.warn("seccomp-lock native library not found on classpath: $resourcePath")
        return@lazy false
      }
      val tmpFile = Files.createTempFile("seccomp_lock", ".so")
      tmpFile.toFile().deleteOnExit()
      stream.use { Files.copy(it, tmpFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
      System.load(tmpFile.toString())
      true
    } catch (e: Exception) {
      log.warn("Failed to load seccomp-lock native library: ${e.message}")
      false
    }
  }

  @JvmStatic
  private external fun installExecveLock()

  /**
   * Installs the execve/execveat deny filter.
   * Safe to call on non-Linux platforms (logs a warning and returns).
   */
  fun lock() {
    if (OsPlatform.current != OsPlatform.LINUX) {
      log.debug("seccomp-lock is only supported on Linux, skipping")
      return
    }
    check(loaded) { "seccomp-lock native library not loaded, refusing to run without execve protection" }
    installExecveLock()
    log.info("seccomp execve/execveat lock installed")
  }
}
