package org.jetbrains.ifed.engine.sandbox.isolation.macos

import java.nio.file.Files
import java.nio.file.Path

object TestSymlinkBlocked {
  @JvmStatic
  fun main(args: Array<String>) {
    val outputDir = Path.of(args[0])
    try {
      Files.createSymbolicLink(outputDir.resolve("evil-link"), Path.of("/etc/passwd"))
      println("SYMLINK_CREATED")
    } catch (e: Exception) {
      println("SYMLINK_BLOCKED: ${e.javaClass.simpleName}")
    }
  }
}
