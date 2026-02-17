package org.jetbrains.ifed.engine.sandbox.isolation.macos

import java.nio.file.Files
import java.nio.file.Path

object TestReadWriteHappyPath {
  @JvmStatic
  fun main(args: Array<String>) {
    val inputFile = Path.of(args[0])
    val outputFile = Path.of(args[1])
    try {
      val content = Files.readString(inputFile)
      Files.writeString(outputFile, content)
      println("SUCCESS")
    } catch (e: Exception) {
      println("FAILED: ${e.javaClass.simpleName}: ${e.message}")
    }
  }
}
