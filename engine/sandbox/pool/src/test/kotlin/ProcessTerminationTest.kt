package org.jetbrains.ifed.engine.sandbox.pool

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

private class TerminationProcess : Process() {
  var running = true
  var refuseTermination = false
  var inspectFailure = false
  var gracefulFailure = false
  var waitFailure = false
  var forceFailure = false
  var forceCalls = 0
  val children = mutableListOf<ProcessHandle>()
  override fun getOutputStream() = ByteArrayOutputStream()
  override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
  override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
  override fun isAlive() = running
  override fun exitValue(): Int = if (running) throw IllegalThreadStateException() else 0
  override fun waitFor() = exitValue()
  override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
    if (waitFailure) throw IllegalStateException("wait failed")
    return !running
  }
  override fun descendants(): Stream<ProcessHandle> {
    if (inspectFailure) throw IllegalStateException("sysctl failed")
    return children.stream()
  }
  override fun destroy() {
    if (gracefulFailure) throw IllegalStateException("destroy failed")
    if (!refuseTermination) running = false
  }
  override fun destroyForcibly(): Process {
    forceCalls++
    if (forceFailure) throw IllegalStateException("force termination failed")
    if (!refuseTermination) running = false
    return this
  }
}

private class TerminationChild : ProcessHandle by ProcessHandle.current() {
  var running = true
  var killFailure = false
  var staysZombie = false
  var killCalls = 0
  override fun isAlive() = running
  override fun destroy() = destroyForcibly()
  override fun destroyForcibly(): Boolean {
    killCalls++
    if (killFailure) throw IllegalStateException("child signal failed")
    if (!staysZombie) running = false
    return true
  }
  override fun onExit(): CompletableFuture<ProcessHandle> = if (running)
    CompletableFuture.failedFuture(IllegalStateException("child still running")) else CompletableFuture.completedFuture(this)
}

class ProcessTerminationTest {
  @Test
  fun `unreaped zombie is treated as stopped`(@TempDir dir: Path) {
    Files.createDirectories(dir.resolve("self"))
    Files.writeString(dir.resolve("self/stat"), "self")
    val child = TerminationChild().apply { staysZombie = true }
    val childDir = Files.createDirectory(dir.resolve(child.pid().toString()))
    Files.writeString(childDir.resolve("stat"), "${child.pid()} (java worker) S 1")
    assertTrue(isWorkerProcessRunning(child, dir))
    Files.writeString(childDir.resolve("stat"), "${child.pid()} (java worker) Z 1")
    assertFalse(isWorkerProcessRunning(child, dir))
    val process = TerminationProcess().apply { children.add(child) }
    val retained = mutableSetOf<ProcessHandle>()

    terminateWorkerProcess(process, retained, "test", dir)

    assertTrue(child.isAlive)
    assertTrue(retained.isEmpty())
  }

  @ParameterizedTest
  @ValueSource(strings = ["inspection", "graceful", "wait"])
  fun `inspection signal and wait failures do not prevent termination`(failure: String) {
    val process = TerminationProcess().apply {
      inspectFailure = failure == "inspection"
      gracefulFailure = failure == "graceful"
      waitFailure = failure == "wait"
    }
    terminateWorkerProcess(process, mutableSetOf(), "test")
    assertFalse(process.isAlive)
    if (failure != "inspection") assertEquals(1, process.forceCalls)
  }

  @Test
  fun `surviving parent is reported after escalation`() {
    val process = TerminationProcess().apply { refuseTermination = true }
    assertFailsWith<IllegalStateException> { terminateWorkerProcess(process, mutableSetOf(), "test") }
    assertTrue(process.isAlive)
    assertEquals(1, process.forceCalls)
  }

  @Test
  fun `one child failure does not skip others and its handle survives for retry`() {
    val failed = TerminationChild().apply { killFailure = true }
    val healthy = TerminationChild()
    val process = TerminationProcess().apply { children.addAll(listOf(failed, healthy)) }
    val retained = mutableSetOf<ProcessHandle>()
    assertFailsWith<IllegalStateException> { terminateWorkerProcess(process, retained, "test") }
    assertFalse(process.isAlive)
    assertFalse(healthy.isAlive)
    assertEquals(1, healthy.killCalls)
    assertEquals<Set<ProcessHandle>>(setOf(failed), retained)

    process.children.clear()
    failed.killFailure = false
    terminateWorkerProcess(process, retained, "test")
    assertFalse(failed.isAlive)
    assertTrue(retained.isEmpty())
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `parent termination failure does not skip known children`(signalsFail: Boolean) {
    val child = TerminationChild()
    val process = TerminationProcess().apply {
      refuseTermination = true
      gracefulFailure = signalsFail
      forceFailure = signalsFail
      children.add(child)
    }
    assertFailsWith<IllegalStateException> { terminateWorkerProcess(process, mutableSetOf(), "test") }
    assertFalse(child.isAlive)
  }
}
