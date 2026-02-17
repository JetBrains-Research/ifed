package org.jetbrains.ifed.engine.sandbox.isolation.macos

import java.nio.file.Files
import java.nio.file.Path

object TestReadFile {
  @JvmStatic
  fun main(args: Array<String>) {
    val file = Path.of(args[0])
    try {
      val content = Files.readString(file)
      println("READ_ALLOWED: $content")
    } catch (e: Exception) {
      println("READ_BLOCKED: ${e.javaClass.simpleName}")
    }
  }
}
