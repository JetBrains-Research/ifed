package org.jetbrains.ifed.engine.sandbox.pool

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.UnsynchronizedAppenderBase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@Tag("sandbox")
class ProcessWorkerRuntimeOutputTest {
  @Test
  fun `stopping a worker while forwarding output does not leak a stream exception`(@TempDir dir: Path) =
    closeOutputWhileForwarding(dir, stopWorker = true)

  @Test
  fun `output failure in an active reader is still reported`(@TempDir dir: Path) {
    val error = assertFailsWith<IOException> { closeOutputWhileForwarding(dir, stopWorker = false) }
    assertEquals("Stream closed", error.message)
  }

  private fun closeOutputWhileForwarding(dir: Path, stopWorker: Boolean) =
    runTest(timeout = 20.seconds) {
      val reading = CountDownLatch(1)
      val resume = CountDownLatch(1)
      val message = "worker-output-${dir.fileName}"
      val logger = LoggerFactory.getLogger(ProcessWorkerRuntime::class.java) as Logger
      val appender = object : UnsynchronizedAppenderBase<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) {
          if (event.formattedMessage == message) {
            reading.countDown()
            check(resume.await(10, TimeUnit.SECONDS)) { "Output reader was not released" }
          }
        }
      }
      val factory = object : ProcessIsolationFactory {
        override fun create(workerId: String) = object : ProcessIsolation {
          override fun setup() {}
          override fun java(args: List<String>) = listOf(
            "/bin/sh", "-c",
            "echo '{\"severity\":\"INFO\",\"message\":\"$message\"}'; touch \"\$1\"; exec sleep 300",
            "output-worker", args[args.indexOf("--ready") + 1],
          )
          override fun close() {}
        }
      }
      val runtime = ProcessWorkerRuntime(
        ProcessWorkerRuntimeConfig(), Files.createFile(dir.resolve("worker.jar")), factory,
      )
      appender.context = logger.loggerContext
      appender.start()
      logger.addAppender(appender)
      try {
        runtime.start()
        assertTrue(reading.await(5, TimeUnit.SECONDS), "Worker output was not forwarded")
        val scopeField = ProcessWorkerRuntime::class.java.getDeclaredField("scope").apply { isAccessible = true }
        val scope = scopeField.get(runtime) as CoroutineScope
        val reader = scope.coroutineContext[Job]!!.children.single()
        val processField = ProcessWorkerRuntime::class.java.getDeclaredField("process").apply { isAccessible = true }
        val output = (processField.get(runtime) as Process).inputStream

        if (stopWorker) runtime.stop()
        // Linux process termination closes stdout; reproduce that on every platform.
        output.close()
        resume.countDown()
        reader.join()

        assertEquals(!stopWorker, runtime.alive())
      } finally {
        resume.countDown()
        runtime.close()
        logger.detachAppender(appender)
        appender.stop()
      }
    }
}
