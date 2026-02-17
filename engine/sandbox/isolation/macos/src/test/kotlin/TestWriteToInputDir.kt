package org.jetbrains.ifed.engine.sandbox.isolation.macos

import java.nio.file.Files
import java.nio.file.Path

object TestWriteToInputDir {
  @JvmStatic
  fun main(args: Array<String>) {
    val inputDir = Path.of(args[0])
    try {
      Files.writeString(inputDir.resolve("injected.txt"), "malicious")
      println("WRITE_ALLOWED")
    } catch (e: Exception) {
      println("WRITE_BLOCKED: ${e.javaClass.simpleName}")
    }
  }
}
