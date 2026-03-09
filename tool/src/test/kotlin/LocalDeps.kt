package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.std.Platform
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

fun createLocalDeps(depsRoot: Path): Path {
  val np = Platform.native ?: error("Unsupported platform")
  val name = "pytorch-agent-bridge"
  val nativeLibsDir = Path.of(
    requireNotNull(System.getProperty("pytorch.native.libs")) { "pytorch.native.libs system property not set" }
  )
  require(Files.isDirectory(nativeLibsDir)) { "Native libs not found at $nativeLibsDir" }

  val versionFile = Path.of(
    requireNotNull(System.getProperty("pytorch.bridge.version")) { "pytorch.bridge.version system property not set" }
  )
  require(Files.isRegularFile(versionFile)) { "Bridge version file not found at $versionFile" }
  val version = Files.readString(versionFile).trim()
  val tarDir = depsRoot.resolve("deps/$name/$version")
  Files.createDirectories(tarDir)
  val tarPath = tarDir.resolve("${np.id}-cpu.tar.gz")

  val process = ProcessBuilder("tar", "-chzf", tarPath.toString(), "-C", nativeLibsDir.toString(), ".")
    .redirectErrorStream(true).start()
  require(process.waitFor() == 0) { "tar failed: ${process.inputStream.bufferedReader().readText()}" }

  val sha256 = sha256(tarPath)
  tarDir.resolve("${np.id}-cpu.tar.gz.sha256").toFile().writeText(sha256)

  return depsRoot
}

private fun sha256(file: Path): String {
  val digest = MessageDigest.getInstance("SHA-256")
  digest.update(Files.readAllBytes(file))
  return digest.digest().joinToString("") { "%02x".format(it) }
}
