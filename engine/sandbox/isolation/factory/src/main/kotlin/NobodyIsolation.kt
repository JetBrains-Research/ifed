package org.jetbrains.ifed.engine.sandbox.isolation.factory

import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolationFactory
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

class NobodyIsolationFactory(private val impl: ProcessIsolationFactory) : ProcessIsolationFactory {
  companion object {
    private val log = LoggerFactory.getLogger(NobodyIsolationFactory::class.java)
  }

  private val supported by lazy {
    try {
      val process = ProcessBuilder("sudo", "-n", "-u", "nobody", "true")
        .redirectErrorStream(true)
        .start()
      val finished = process.waitFor(5, TimeUnit.SECONDS)
      if (!finished) process.destroyForcibly()
      finished && process.exitValue() == 0
    } catch (_: Exception) {
      log.info("Cannot run workers as 'nobody'. Workers will run as the current user.")
      false
    }
  }

  override fun create(workerId: String): ProcessIsolation {
    val base = impl.create(workerId)
    return if (supported) NobodyIsolation(base) else base
  }
}

class NobodyIsolation(private val wrapee: ProcessIsolation) : ProcessIsolation {
  override fun setup() = wrapee.setup()
  override fun javaCommand(args: List<String>) = listOf("sudo", "-n", "-u", "nobody") + wrapee.javaCommand(args)
  override fun close() = wrapee.close()
}
