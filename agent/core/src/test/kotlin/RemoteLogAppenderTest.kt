package org.jetbrains.ifed.agent.core

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class RemoteLogAppenderTest {

  private val capturedBatches = mutableListOf<AgentLogBatch>()

  private val fakeAssigner = object : AssignerApi {
    override suspend fun assign(request: AgentTaskRequest) = AgentAssignment("", emptyList())
    override suspend fun propose(proposal: AgentProposal) = AgentProposalDecision(proposal, null)
    override suspend fun submit(result: AgentSubmission) = true
    override suspend fun resolveDependencies(request: DependencyResolveRequest) = throw UnsupportedOperationException()
    override suspend fun ingestLogs(batch: AgentLogBatch) { capturedBatches.add(batch) }
    override suspend fun abort(batch: AgentAbortBatch) {}
  }

  private lateinit var appender: RemoteLogAppender
  private lateinit var testLogger: Logger

  @BeforeEach
  fun setUp() {
    capturedBatches.clear()
    val context = LoggerFactory.getILoggerFactory() as LoggerContext
    appender = RemoteLogAppender(fakeAssigner)
    appender.context = context
    appender.start()

    testLogger = LoggerFactory.getLogger("test.agent") as Logger
    testLogger.addAppender(appender)
    testLogger.level = Level.TRACE
  }

  @AfterEach
  fun tearDown() {
    MDC.clear()
    testLogger.detachAppender(appender)
    appender.stop()
  }

  private fun setTaskMdc(agentId: String = "agent-42", taskId: String = "task-99",
                         population: String = "/test/pop", iterationId: String? = "iter-7") {
    MDC.put(RemoteLogAppender.MDC_AGENT_ID, agentId)
    MDC.put(RemoteLogAppender.MDC_TASK_ID, taskId)
    MDC.put(RemoteLogAppender.MDC_POPULATION, population)
    iterationId?.let { MDC.put(RemoteLogAppender.MDC_ITERATION_ID, it) }
  }

  @Test
  fun `log event with MDC populates all batch and entry fields correctly`() = runTest(timeout = 5.seconds) {
    val before = System.currentTimeMillis()
    setTaskMdc(
      agentId = "my-agent",
      taskId = "my-task",
      population = "/jetbrains/ij",
      iterationId = "iter-42",
    )
    testLogger.warn("hello from agent")
    appender.stop() // triggers flush
    val after = System.currentTimeMillis()

    assertEquals(1, capturedBatches.size)
    val batch = capturedBatches[0]
    // batch-level fields come from MDC
    assertEquals("my-agent", batch.agentId)
    assertEquals("my-task", batch.taskId)
    assertEquals("/jetbrains/ij", batch.population)
    assertEquals("iter-42", batch.iterationId)
    // entry-level fields come from the log event
    val entry = batch.entries.single()
    assertEquals("hello from agent", entry.message)
    assertEquals("WARN", entry.level)
    assertEquals("test.agent", entry.loggerName)
    val ts = entry.timestamp!!
    assertTrue(ts in before..(after + 100), "timestamp $ts not in [$before, ${after + 100}]")
  }

  @Test
  fun `log events without MDC are ignored`() = runTest(timeout = 5.seconds) {
    testLogger.info("should be ignored")
    appender.stop()

    assertTrue(capturedBatches.isEmpty())
  }

  @Test
  fun `multiple entries are batched together`() = runTest(timeout = 5.seconds) {
    setTaskMdc()
    testLogger.info("first")
    testLogger.warn("second")
    testLogger.error("third")
    appender.stop()

    val allEntries = capturedBatches.flatMap { it.entries }
    assertEquals(3, allEntries.size)
    assertEquals("first", allEntries[0].message)
    assertEquals("second", allEntries[1].message)
    assertEquals("third", allEntries[2].message)
  }

  @Test
  fun `entries from different tasks are grouped into separate batches`() = runTest(timeout = 5.seconds) {
    setTaskMdc(taskId = "task-A")
    testLogger.info("from A")
    MDC.put(RemoteLogAppender.MDC_TASK_ID, "task-B")
    testLogger.info("from B")
    appender.stop()

    assertEquals(2, capturedBatches.size)
    val taskIds = capturedBatches.map { it.taskId }.toSet()
    assertEquals(setOf("task-A", "task-B"), taskIds)
  }

  @Test
  fun `MDC cleared means subsequent logs are not forwarded`() = runTest(timeout = 5.seconds) {
    setTaskMdc()
    testLogger.info("forwarded")
    MDC.clear()
    testLogger.info("not forwarded")
    appender.stop()

    val allEntries = capturedBatches.flatMap { it.entries }
    assertEquals(1, allEntries.size)
    assertEquals("forwarded", allEntries[0].message)
  }

  @Test
  fun `exception in ingestLogs does not propagate`() = runTest(timeout = 5.seconds) {
    val throwingAssigner = object : AssignerApi {
      override suspend fun assign(request: AgentTaskRequest) = AgentAssignment("", emptyList())
      override suspend fun propose(proposal: AgentProposal) = AgentProposalDecision(proposal, null)
      override suspend fun submit(result: AgentSubmission) = true
      override suspend fun resolveDependencies(request: DependencyResolveRequest) = throw UnsupportedOperationException()
      override suspend fun ingestLogs(batch: AgentLogBatch) { throw RuntimeException("boom") }
      override suspend fun abort(batch: AgentAbortBatch) {}
    }
    val throwAppender = RemoteLogAppender(throwingAssigner)
    throwAppender.context = LoggerFactory.getILoggerFactory() as LoggerContext
    throwAppender.start()
    testLogger.addAppender(throwAppender)

    setTaskMdc()
    testLogger.info("msg")
    throwAppender.stop() // should not throw

    testLogger.detachAppender(throwAppender)
  }
}
