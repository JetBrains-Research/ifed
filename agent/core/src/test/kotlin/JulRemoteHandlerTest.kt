package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.assigner.api.http.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JulRemoteHandlerTest {

  private val capturedBatches = mutableListOf<AgentLogBatch>()

  private val fakeAssigner = object : AssignerAgentApi {
    override suspend fun assign(request: AgentTaskRequest) = AgentAssignment("", emptyList())
    override suspend fun propose(proposal: AgentProposal) = AgentProposalDecision(proposal, null)
    override suspend fun submit(result: AgentSubmission) = true
    override suspend fun resolveDependencies(request: DependencyResolveRequest) = throw UnsupportedOperationException()
    override suspend fun ingestLogs(batch: AgentLogBatch) { capturedBatches.add(batch) }
    override suspend fun abort(batch: AgentAbortBatch) {}
  }

  private lateinit var sink: RemoteLogSink
  private lateinit var handler: JulRemoteHandler
  private lateinit var logger: Logger

  // JUL keeps only weak references to the loggers it hands out; hold this one for the duration of the test.
  private val heldLogger: Logger = Logger.getLogger("org.jetbrains.ifed.julTest")

  @BeforeEach
  fun setUp() {
    capturedBatches.clear()
    logger = heldLogger
    logger.useParentHandlers = false
    sink = RemoteLogSink(fakeAssigner)
    handler = JulRemoteHandler.install(logger.name, sink, "DEBUG")
  }

  @AfterEach
  fun tearDown() {
    MDC.clear()
    handler.close()
    logger.level = null
  }

  private fun setTaskMdc(agentId: String = "agent-42", taskId: String = "task-99",
                         population: String = "/test/pop", iterationId: String? = "iter-7") {
    MDC.put(RemoteLogSink.MDC_AGENT_ID, agentId)
    MDC.put(RemoteLogSink.MDC_TASK_ID, taskId)
    MDC.put(RemoteLogSink.MDC_POPULATION, population)
    iterationId?.let { MDC.put(RemoteLogSink.MDC_ITERATION_ID, it) }
  }

  @Test
  fun `install raises the logger level and close restores it`() {
    // "DEBUG" -> FINE is finer than the JUL default of INFO, so the level must have been lowered.
    assertEquals(Level.FINE, logger.level)
    handler.close()
    assertNull(logger.level)
    assertTrue(logger.handlers.none { it === handler })
  }

  @Test
  fun `recreation does not retain a handler or let an old close change the new level`() {
    handler.close()
    for (previous in listOf(null, Level.WARNING, Level.FINEST)) {
      logger.level = previous
      val installed = JulRemoteHandler.install(logger.name, RemoteLogSink(fakeAssigner), "DEBUG")
      installed.close()
      assertEquals(previous, logger.level)
      assertTrue(logger.handlers.none { it === installed })
      val replacement = JulRemoteHandler.install(logger.name, RemoteLogSink(fakeAssigner), "DEBUG")
      try {
        installed.close()
        assertEquals(if (previous == Level.FINEST) Level.FINEST else Level.FINE, logger.level)
      } finally {
        replacement.close()
      }
      assertEquals(previous, logger.level)
    }
  }

  @Test
  fun `close preserves a later host level change and rejects late records`() {
    setTaskMdc()
    logger.level = Level.SEVERE
    handler.close()
    handler.publish(LogRecord(Level.SEVERE, "after close"))
    handler.close()
    assertEquals(Level.SEVERE, logger.level)
    assertTrue(capturedBatches.isEmpty())
  }

  @Test
  fun `records with MDC are forwarded`() {
    setTaskMdc()
    logger.info("hello from agent")
    handler.close()

    assertEquals(1, capturedBatches.size)
    val batch = capturedBatches[0]
    assertEquals("agent-42", batch.agentId)
    assertEquals("task-99", batch.taskId)
    assertEquals("/test/pop", batch.population)
    assertEquals("iter-7", batch.iterationId)
    assertEquals("hello from agent", batch.entries[0].message)
    assertEquals("org.jetbrains.ifed.julTest", batch.entries[0].loggerName)
    assertTrue(batch.entries[0].timestamp!! > 0)
  }

  @Test
  fun `records without MDC are dropped`() {
    logger.info("should be ignored")
    handler.close()

    assertTrue(capturedBatches.isEmpty())
  }

  @Test
  fun `JUL levels map to slf4j level names`() {
    setTaskMdc()
    logger.severe("a")
    logger.warning("b")
    logger.info("c")
    logger.fine("d")
    handler.close()

    val levels = capturedBatches.flatMap { it.entries }.map { it.level }
    assertEquals(listOf("ERROR", "WARN", "INFO", "DEBUG"), levels)
  }

  @Test
  fun `records below the handler level are dropped`() {
    setTaskMdc()
    logger.level = Level.ALL
    logger.finest("too fine for DEBUG")
    handler.close()

    assertTrue(capturedBatches.isEmpty())
  }

  @Test
  fun `entries from different tasks are grouped into separate batches`() {
    setTaskMdc(taskId = "task-A")
    logger.info("from A")
    MDC.put(RemoteLogSink.MDC_TASK_ID, "task-B")
    logger.info("from B")
    handler.close()

    assertEquals(setOf("task-A", "task-B"), capturedBatches.map { it.taskId }.toSet())
  }

  @Test
  fun `thrown is appended to the message`() {
    setTaskMdc()
    val record = LogRecord(Level.SEVERE, "it broke")
    record.loggerName = logger.name
    record.thrown = IllegalStateException("boom")
    handler.publish(record)
    handler.close()

    val message = capturedBatches[0].entries[0].message
    assertTrue(message.startsWith("it broke"), message)
    assertTrue(message.contains("IllegalStateException"), message)
    assertTrue(message.contains("boom"), message)
  }

  @Test
  fun `parameterized messages are formatted`() {
    setTaskMdc()
    logger.log(Level.INFO, "task {0} done", arrayOf<Any>("t-1"))
    handler.close()

    assertEquals("task t-1 done", capturedBatches[0].entries[0].message)
  }
}
