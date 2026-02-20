package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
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
) : ProcessIsolation {
  private val scriptPath = tmpDir.resolve("sandbox.sh")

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
    scriptPath.writeText(
      SandboxScript.generate(config, rootDir, javaHome.resolve("bin/java"), localSeccomp, setOf(tmpDir))
    )
    Files.setPosixFilePermissions(scriptPath, PosixFilePermissions.fromString("rwx------"))
  }

  override fun java(args: List<String>) = listOf(
    "/bin/sh", scriptPath.toString(),
    "-Xmx${config.memoryLimitMb}m",
    "-XX:ActiveProcessorCount=${config.cpuLimit}",
    "-Djava.io.tmpdir=$tmpDir"
  ) + args

  override fun close() {}
}
