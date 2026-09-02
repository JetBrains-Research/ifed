package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.slf4j.LoggerFactory
import org.slf4j.MDC

/**
 * Installs remote log sharing on whichever logging framework the host actually uses.
 *
 * Logback is not guaranteed to be present: it is stripped from the published agent fat jar, and the
 * IntelliJ platform binds SLF4J to `java.util.logging` instead. Sharing logs is a diagnostics feature,
 * so an unsupported host must degrade to a warning rather than fail agent creation.
 */
object RemoteLogSharing {
  const val IFED_LOGGER_NAME = "org.jetbrains.ifed"

  private val log = LoggerFactory.getLogger(RemoteLogSharing::class.java)

  /** Returns a handle that uninstalls the sharing again, or null when no logging framework could be hooked. */
  fun install(
    assigner: AssignerAgentApi,
    level: String,
    classLoader: ClassLoader = RemoteLogSharing::class.java.classLoader,
  ): AutoCloseable? {
    // Fails soft on LinkageError too: a missing logback superclass arrives as NoClassDefFoundError.
    try {
      val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
      val sink = RemoteLogSink(assigner)
      // `root is ch.qos.logback.classic.Logger` would compile to instanceof, which resolves the class and
      // throws where logback is absent — exactly the failure being avoided. Probe it reflectively instead,
      // without initializing it, and keep every logback reference inside LogbackRemoteAppender.
      val logbackLogger = runCatching {
        Class.forName("ch.qos.logback.classic.Logger", false, classLoader)
      }.getOrNull()
      val installed = when {
        logbackLogger != null && logbackLogger.isInstance(root) -> LogbackRemoteAppender.install(root, sink, level)
        else -> JulRemoteHandler.install(IFED_LOGGER_NAME, sink, level).let { handler -> AutoCloseable { handler.close() } }
      }
      log.info("Remote log sharing installed at level {}", level)
      return installed
    } catch (e: Throwable) {
      log.warn("Remote log sharing unavailable", e)
      return null
    }
  }

  /** Marks logs as agent startup, which runs before the server hands out an agent id or a task to own them. */
  suspend fun <T> withBootstrapMdc(population: String, block: suspend () -> T): T {
    val stage = MDC.get(RemoteLogSink.MDC_STAGE)
    val previousPopulation = MDC.get(RemoteLogSink.MDC_POPULATION)
    MDC.put(RemoteLogSink.MDC_STAGE, RemoteLogSink.STAGE_BOOTSTRAP)
    MDC.put(RemoteLogSink.MDC_POPULATION, population)
    try {
      return withContext(MDCContext()) { block() }
    } finally {
      restore(RemoteLogSink.MDC_STAGE, stage)
      restore(RemoteLogSink.MDC_POPULATION, previousPopulation)
    }
  }

  private fun restore(key: String, value: String?) {
    if (value == null) MDC.remove(key) else MDC.put(key, value)
  }
}
