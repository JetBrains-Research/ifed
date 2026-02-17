package org.jetbrains.ifed.engine.sandbox.isolation.macos

import java.nio.file.Files
import java.nio.file.Path

object TestWriteToOutputDir {
  @JvmStatic
  fun main(args: Array<String>) {
    val outputFile = Path.of(args[0])
    try {
      Files.writeString(outputFile, "sandbox-output")
      println("WRITE_ALLOWED")
    } catch (e: Exception) {
      println("WRITE_BLOCKED: ${e.javaClass.simpleName}")
    }
  }
}
