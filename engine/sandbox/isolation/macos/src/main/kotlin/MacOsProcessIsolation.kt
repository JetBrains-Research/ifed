package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.writeText

class MacOsProcessIsolation(
  private val config: IsolationConfig,
  private val javaHome: Path,
  private val tmpDir: Path,
) : ProcessIsolation {
  private val profilePath = tmpDir.resolve("profile.sb")

  override fun setup() {
    profilePath.writeText(SandboxProfile.generate(config))
    Files.setPosixFilePermissions(profilePath, PosixFilePermissions.fromString("rw-r--r--"))
  }

  override fun java(args: List<String>) = listOf(
    "sandbox-exec", "-f", profilePath.toString(),
    javaHome.resolve("bin/java").toString(),
    "-Xmx${config.memoryLimitMb}m",
    "-XX:ActiveProcessorCount=${config.cpuLimit}",
    "-Djava.io.tmpdir=$tmpDir"
  ) + args

  override fun close() {}
}
