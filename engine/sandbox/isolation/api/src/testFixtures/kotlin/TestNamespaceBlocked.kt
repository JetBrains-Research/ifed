package org.jetbrains.ifed.engine.sandbox.isolation.test

import java.util.concurrent.TimeUnit

/**
 * Executes a native binary (passed as args[0]) that attempts to create
 * a user namespace via clone(CLONE_NEWUSER).  The binary should print
 * "NAMESPACE_BLOCKED" if seccomp correctly denies the call, or
 * "NAMESPACE_ESCAPE" if the call succeeds.
 */
object TestNamespaceBlocked {
  @JvmStatic
  fun main(args: Array<String>) {
    val binaryPath = args[0]
    try {
      val process = ProcessBuilder(binaryPath)
        .redirectErrorStream(true)
        .start()
      val output = process.inputStream.bufferedReader().readText().trim()
      val finished = process.waitFor(10, TimeUnit.SECONDS)
      if (!finished) {
        process.destroyForcibly()
        println("EXEC_TIMEOUT")
        return
      }
      println(output)
    } catch (e: Exception) {
      println("EXEC_FAILED: ${e.javaClass.simpleName}: ${e.message}")
    }
  }
}
