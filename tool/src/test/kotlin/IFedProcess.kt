package org.jetbrains.ifed.tool

import kotlinx.coroutines.channels.Channel
import org.jetbrains.ifed.common.std.fireTermSignal
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream

private val sharedAsyncOutput = StringBuilder()
private val originalOut: PrintStream = System.out

fun resetAsyncOutput() {
  synchronized(sharedAsyncOutput) { sharedAsyncOutput.clear() }
}

private fun installSharedStream() {
  System.setOut(PrintStream(object : OutputStream() {
    override fun write(b: Int) {
      synchronized(sharedAsyncOutput) { sharedAsyncOutput.append(b.toChar()) }
      originalOut.write(b)
    }
    override fun write(buf: ByteArray, off: Int, len: Int) {
      synchronized(sharedAsyncOutput) { sharedAsyncOutput.append(String(buf, off, len)) }
      originalOut.write(buf, off, len)
    }
    override fun flush() = originalOut.flush()
  }, true))
}

fun ifed(command: String, join: Boolean = true): IFedProcess {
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
  return IFedProcess.async(command)
}

class IFedProcess private constructor(private val shared: Boolean) : AutoCloseable {
  val lines = Channel<String>(Channel.UNLIMITED)
  private val captured = StringBuilder()
  @Volatile var error: Throwable? = null
  private var thread: Thread? = null

  companion object {
    fun completed(output: String): IFedProcess {
      val p = IFedProcess(shared = false)
      p.captured.append(output)
      p.lines.close()
      return p
    }

    fun async(command: String): IFedProcess {
      installSharedStream()
      val p = IFedProcess(shared = true)
      p.thread = Thread({
        try {
          run(command.split(" ").toTypedArray())
        } catch (e: Throwable) {
          p.error = e
        } finally {
          p.lines.close()
        }
      }, "ifed: $command").apply {
        isDaemon = true
        start()
      }
      return p
    }
  }

  fun output(): String {
    if (shared) return synchronized(sharedAsyncOutput) { sharedAsyncOutput.toString() }
    return synchronized(captured) { captured.toString() }
  }

  fun awaitOutput(substring: String, timeoutMs: Long = 30_000) {
    if (output().contains(substring)) return
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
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
