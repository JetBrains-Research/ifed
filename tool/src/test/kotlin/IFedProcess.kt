package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.std.fireTermSignal
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream

class OutputCapture : AutoCloseable {
  private val buffer = StringBuilder()
  private var prevOut: PrintStream? = null

  fun install() {
    prevOut = System.out
    val passthrough = prevOut!!
    System.setOut(PrintStream(object : OutputStream() {
      override fun write(b: Int) {
        synchronized(buffer) { buffer.append(b.toChar()) }
        passthrough.write(b)
      }
      override fun write(buf: ByteArray, off: Int, len: Int) {
        synchronized(buffer) { buffer.append(String(buf, off, len)) }
        passthrough.write(buf, off, len)
      }
      override fun flush() = passthrough.flush()
    }, true))
  }

  fun output(): String = synchronized(buffer) { buffer.toString() }

  fun clear() = synchronized(buffer) { buffer.clear() }

  override fun close() {
    prevOut?.let { System.setOut(it) }
    clear()
  }
}

fun ifed(command: String, join: Boolean = true, capture: OutputCapture? = null): IFedProcess {
  if (join) {
    val baos = ByteArrayOutputStream()
    val old = System.out
    System.setOut(PrintStream(baos, true))
    try {
      run(command.split(" ").toTypedArray())
    } finally {
      System.setOut(old)
    }
    return IFedProcess.completed(baos.toString())
  }
  return IFedProcess.async(command, capture ?: error("OutputCapture required for async ifed()"))
}

class IFedProcess private constructor(private val capture: OutputCapture?) : AutoCloseable {
  private val captured = StringBuilder()
  @Volatile var error: Throwable? = null
  private var thread: Thread? = null

  companion object {
    fun completed(output: String): IFedProcess {
      val p = IFedProcess(capture = null)
      p.captured.append(output)
      return p
    }

    fun async(command: String, capture: OutputCapture): IFedProcess {
      capture.install()
      val p = IFedProcess(capture)
      p.thread = Thread({
        try {
          run(command.split(" ").toTypedArray())
        } catch (e: Throwable) {
          p.error = e
        }
      }, "ifed: $command").apply {
        isDaemon = true
        start()
      }
      return p
    }
  }

  fun output(): String {
    if (capture != null) return capture.output()
    return synchronized(captured) { captured.toString() }
  }

  fun awaitOutput(substring: String, timeoutMs: Long = 30_000) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      error?.let { throw IllegalStateException("ifed command failed while waiting for '$substring'", it) }
      if (output().contains(substring)) return
      Thread.sleep(100)
    }
    error("Timeout waiting for '$substring' in output:\n${output().take(1000)}")
  }

  fun join(timeoutMs: Long = 10_000) {
    thread?.join(timeoutMs)
    error?.let { throw it }
  }

  override fun close() {
    fireTermSignal()
    thread?.join(10_000)
  }
}
