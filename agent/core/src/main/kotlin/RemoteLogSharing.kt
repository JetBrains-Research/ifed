package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.slf4j.LoggerFactory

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

  fun install(
    assigner: AssignerAgentApi,
    level: String,
    classLoader: ClassLoader = RemoteLogSharing::class.java.classLoader,
  ) {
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
      when {
        logbackLogger != null && logbackLogger.isInstance(root) -> LogbackRemoteAppender.install(root, sink, level)
        else -> JulRemoteHandler.install(IFED_LOGGER_NAME, sink, level)
      }
      log.info("Remote log sharing installed at level {}", level)
    } catch (e: Throwable) {
      log.warn("Remote log sharing unavailable", e)
    }
  }
}
