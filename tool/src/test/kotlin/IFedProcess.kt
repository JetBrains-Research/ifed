package org.jetbrains.ifed.tool

import java.util.concurrent.TimeUnit

/** Thread-safe sink for a subprocess's merged stdout/stderr; can be shared across processes. */
class OutputCapture : AutoCloseable {
  private val buffer = StringBuilder()

  fun append(s: String) = synchronized(buffer) { buffer.append(s) }

  fun output(): String = synchronized(buffer) { buffer.toString() }

  fun clear() = synchronized(buffer) { buffer.clear() }

  override fun close() {
    clear()
  }
}

private val JVM_ARGS = listOf(
  "--add-opens", "java.base/java.lang=ALL-UNNAMED",
  "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
  "--add-opens", "java.base/java.io=ALL-UNNAMED",
  "--add-opens", "java.base/java.nio=ALL-UNNAMED",
  "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
  "--add-opens", "java.base/java.util=ALL-UNNAMED",
  "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
  "-Xmx2g",
  "-Dfile.encoding=UTF-8",
)

// System properties the build sets on the test worker that the tool resolves at runtime.
private val FORWARDED_PROPS = listOf(
  "pytorch.test.venv",
  "ifed.pytorch.home",
  "pytorch.native.libs",
  "IFED_BRIDGE_PATH",
  "pytorch.bridge.version",
)

private const val JOIN_COMPLETION_TIMEOUT_MS = 240_000L

fun ifed(command: String, join: Boolean = true, capture: OutputCapture? = null): IFedProcess {
  val proc = IFedProcess.launch(command, capture)
  if (join) {
    proc.awaitCompletion(JOIN_COMPLETION_TIMEOUT_MS)
    proc.checkExit()
  }
  return proc
}

/** Runs `ifed` as an isolated subprocess so the heavy in-process simulator cannot destabilize the test JVM. */
class IFedProcess private constructor(
  private val process: Process,
  private val capture: OutputCapture?,
  private val command: String,
) : AutoCloseable {
  private val ownBuffer = StringBuilder()
  private val reader: Thread

  init {
    reader = Thread({
      process.inputStream.bufferedReader().use { r ->
        val buf = CharArray(4096)
        while (true) {
          val n = r.read(buf)
          if (n < 0) break
          val s = String(buf, 0, n)
          synchronized(ownBuffer) { ownBuffer.append(s) }
          capture?.append(s)
          System.out.print(s)
        }
      }
    }, "ifed-out: $command").apply { isDaemon = true; start() }
  }

  fun output(): String =
    if (capture != null) capture.output() else synchronized(ownBuffer) { ownBuffer.toString() }

  fun pid(): Long = process.pid()

  fun sendSigint() {
    check(process.isAlive) { "Cannot interrupt an exited process" }
    val signal = ProcessBuilder("kill", "-INT", process.pid().toString()).start()
    check(signal.waitFor(5, TimeUnit.SECONDS) && signal.exitValue() == 0) {
      "Could not send SIGINT to ifed process ${process.pid()}"
    }
  }

  fun awaitOutput(substring: String, timeoutMs: Long = 30_000) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (output().contains(substring)) return
      if (!process.isAlive) {
        reader.join(2_000)
        if (output().contains(substring)) return
        error("ifed exited (code ${process.exitValue()}) before '$substring' appeared:\n${output().takeLast(2_000)}")
      }
      Thread.sleep(100)
    }
    error("Timeout waiting for '$substring' in output:\n${output().takeLast(2_000)}")
  }

  fun join(timeoutMs: Long = 10_000) {
    if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) reader.join(2_000)
  }

  fun awaitCompletion(timeoutMs: Long) {
    if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
      close()
      error("Timeout ($timeoutMs ms) waiting for `ifed $command` to finish:\n${output().takeLast(2_000)}")
    }
    reader.join(2_000)
  }

  fun checkExit() {
    val code = process.exitValue()
    if (code != 0) error("`ifed $command` failed with exit code $code:\n${output().takeLast(2_000)}")
  }

  fun exitCode(): Int = process.exitValue()

  override fun close() {
    if (process.isAlive) {
      process.descendants().forEach { it.destroy() }
      process.destroy()
      if (!process.waitFor(15, TimeUnit.SECONDS)) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
        process.waitFor(5, TimeUnit.SECONDS)
      }
    }
    reader.join(2_000)
  }

  companion object {
    fun launch(command: String, capture: OutputCapture?): IFedProcess {
      val javaBin = "${System.getProperty("java.home")}/bin/java"
      val cmd = mutableListOf(javaBin)
      cmd += JVM_ARGS
      FORWARDED_PROPS.forEach { key ->
        System.getProperty(key)?.let { cmd += "-D$key=$it" }
      }
      cmd += listOf("-cp", System.getProperty("java.class.path"), "org.jetbrains.ifed.tool.MainKt")
      cmd += command.split(" ").filter { it.isNotEmpty() }
      val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
      return IFedProcess(process, capture, command)
    }
  }
}
