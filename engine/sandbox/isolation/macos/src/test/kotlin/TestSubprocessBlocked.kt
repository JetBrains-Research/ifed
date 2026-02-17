package org.jetbrains.ifed.engine.sandbox.isolation.macos

object TestSubprocessBlocked {
  @JvmStatic
  fun main(args: Array<String>) {
    try {
      val process = ProcessBuilder("echo", "hello")
        .redirectErrorStream(true)
        .start()
      val output = process.inputStream.bufferedReader().readText().trim()
      val exitCode = process.waitFor()
      println("SUBPROCESS_ALLOWED: exit=$exitCode output=$output")
    } catch (e: Exception) {
      println("SUBPROCESS_BLOCKED: ${e.javaClass.simpleName}")
    }
  }
}
