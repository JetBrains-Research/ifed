package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertNotNull

/**
 * The IntelliJ platform has no logback and binds SLF4J to `java.util.logging`. Logback is on this
 * module's test classpath, so a filtering class loader stands in for that host.
 */
class RemoteLogSharingTest {

  private val capturedBatches = mutableListOf<AgentLogBatch>()

  private val fakeAssigner = object : AssignerAgentApi {
    override suspend fun assign(request: AgentTaskRequest) = AgentAssignment("", emptyList())
    override suspend fun propose(proposal: AgentProposal) = AgentProposalDecision(proposal, null)
    override suspend fun submit(result: AgentSubmission) = true
    override suspend fun resolveDependencies(request: DependencyResolveRequest) = throw UnsupportedOperationException()
    override suspend fun ingestLogs(batch: AgentLogBatch) { capturedBatches.add(batch) }
    override suspend fun abort(batch: AgentAbortBatch) {}
  }

  /** Hides logback from `Class.forName`, the way a host that never shipped it would. */
  private class WithoutLogback(parent: ClassLoader) : ClassLoader(parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
      if (name.startsWith("ch.qos.logback.")) throw ClassNotFoundException(name)
      return super.loadClass(name, resolve)
    }
  }

  // JUL keeps only a weak reference to the loggers it hands out.
  private val ifedLogger: Logger = Logger.getLogger(RemoteLogSharing.IFED_LOGGER_NAME)
  private val installations = mutableListOf<AutoCloseable>()

  private fun install(assigner: AssignerAgentApi, level: String, loader: ClassLoader = javaClass.classLoader) =
    assertNotNull(RemoteLogSharing.install(assigner, level, loader)).also { installations.add(it) }

  @AfterEach
  fun tearDown() {
    MDC.clear()
    installations.asReversed().forEach { it.close() }
    ifedLogger.handlers.filterIsInstance<JulRemoteHandler>().forEach { it.close() }
    ifedLogger.level = null
  }

  @Test
  fun `install falls back to the JUL handler and forwards entries when logback is absent`() {
    val installation = install(fakeAssigner, "DEBUG", WithoutLogback(javaClass.classLoader))

    val handler = ifedLogger.handlers.filterIsInstance<JulRemoteHandler>().single()
    // Item 5: JUL gates on the logger's own effective level before handlers run.
    assertEquals(Level.FINE, ifedLogger.level)

    MDC.put(RemoteLogSink.MDC_AGENT_ID, "agent-1")
    MDC.put(RemoteLogSink.MDC_TASK_ID, "task-1")
    Logger.getLogger("${RemoteLogSharing.IFED_LOGGER_NAME}.agent.core.Test").fine("shared")
    installation.close()

    assertEquals(1, capturedBatches.size)
    assertEquals("shared", capturedBatches[0].entries[0].message)
    assertEquals("DEBUG", capturedBatches[0].entries[0].level)
    assertNull(ifedLogger.level)
  }

  @Test
  fun `install never throws when no logging framework can be hooked`() {
    // A class loader that hides logback *and* an assigner that always fails: install must stay silent.
    val brokenAssigner = object : AssignerAgentApi {
      override suspend fun assign(request: AgentTaskRequest) = AgentAssignment("", emptyList())
      override suspend fun propose(proposal: AgentProposal) = AgentProposalDecision(proposal, null)
      override suspend fun submit(result: AgentSubmission) = true
      override suspend fun resolveDependencies(request: DependencyResolveRequest) = throw UnsupportedOperationException()
      override suspend fun ingestLogs(batch: AgentLogBatch) = throw RuntimeException("boom")
      override suspend fun abort(batch: AgentAbortBatch) {}
    }
    install(brokenAssigner, "INFO", WithoutLogback(javaClass.classLoader))

    MDC.put(RemoteLogSink.MDC_AGENT_ID, "agent-1")
    MDC.put(RemoteLogSink.MDC_TASK_ID, "task-1")
    Logger.getLogger("${RemoteLogSharing.IFED_LOGGER_NAME}.agent.core.Test").info("no crash")
    ifedLogger.handlers.filterIsInstance<JulRemoteHandler>().forEach { it.close() }
  }

  @Test
  fun `the bootstrap scope restores the mdc a task had before it`() = runTest {
    MDC.put(RemoteLogSink.MDC_POPULATION, "/outer")

    val inside = RemoteLogSharing.withBootstrapMdc("/test") {
      MDC.get(RemoteLogSink.MDC_STAGE) to MDC.get(RemoteLogSink.MDC_POPULATION)
    }

    assertEquals(RemoteLogSink.STAGE_BOOTSTRAP to "/test", inside)
    assertEquals("/outer", MDC.get(RemoteLogSink.MDC_POPULATION))
    assertNull(MDC.get(RemoteLogSink.MDC_STAGE))
  }

  @Test
  fun `install uses the logback appender when logback is the binding`() {
    val installation = install(fakeAssigner, "DEBUG")

    assertTrue(ifedLogger.handlers.none { it is JulRemoteHandler }, "JUL fallback must not be used")
    val root = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
    val appender = root.iteratorForAppenders().asSequence().filterIsInstance<LogbackRemoteAppender>().single()
    installation.close()
    assertTrue(root.iteratorForAppenders().asSequence().none { it === appender })
  }
}
