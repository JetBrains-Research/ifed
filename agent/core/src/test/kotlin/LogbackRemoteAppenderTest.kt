package org.jetbrains.ifed.agent.core

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.filter.ThresholdFilter
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class LogbackRemoteAppenderTest {

  private val capturedBatches = mutableListOf<AgentLogBatch>()

  private val fakeAssigner = object : AssignerAgentApi {
    override suspend fun assign(request: AgentTaskRequest) = AgentAssignment("", emptyList())
    override suspend fun propose(proposal: AgentProposal) = AgentProposalDecision(proposal, null)
    override suspend fun submit(result: AgentSubmission) = true
    override suspend fun resolveDependencies(request: DependencyResolveRequest) = throw UnsupportedOperationException()
    override suspend fun ingestLogs(batch: AgentLogBatch) { capturedBatches.add(batch) }
    override suspend fun abort(batch: AgentAbortBatch) {}
  }

  private lateinit var appender: LogbackRemoteAppender
  private lateinit var testLogger: Logger

  @BeforeEach
  fun setUp() {
    capturedBatches.clear()
    val context = LoggerFactory.getILoggerFactory() as LoggerContext
    appender = LogbackRemoteAppender(RemoteLogSink(fakeAssigner))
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
    MDC.put(RemoteLogSink.MDC_AGENT_ID, agentId)
    MDC.put(RemoteLogSink.MDC_TASK_ID, taskId)
    MDC.put(RemoteLogSink.MDC_POPULATION, population)
    iterationId?.let { MDC.put(RemoteLogSink.MDC_ITERATION_ID, it) }
  }

  @Test
  fun `closing installation restores levels and removes only its own filters`() {
    val context = LoggerContext()
    try {
      val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).apply { level = Level.INFO }
      val logger = context.getLogger(RemoteLogSharing.IFED_LOGGER_NAME)
      val console = ListAppender<ILoggingEvent>().apply { this.context = context; start() }
      val existing = ThresholdFilter().apply { setLevel("TRACE"); start() }
      console.addFilter(existing)
      logger.addAppender(console)

      for (previous in listOf(null, Level.WARN, Level.TRACE)) {
        logger.level = previous
        val installation = LogbackRemoteAppender.install(root, RemoteLogSink(fakeAssigner), "DEBUG")
        val remote = root.iteratorForAppenders().asSequence().filterIsInstance<LogbackRemoteAppender>().single()
        try {
          assertEquals(if (previous == Level.TRACE) Level.TRACE else Level.DEBUG, logger.level)
          assertEquals(if (previous == Level.TRACE) 1 else 2, console.copyOfAttachedFiltersList.size)
          val addedByHost = ThresholdFilter().apply { setLevel("DEBUG"); start() }
          console.addFilter(addedByHost)
          installation.close()

          assertEquals(previous, logger.level)
          assertEquals(listOf(existing, addedByHost), console.copyOfAttachedFiltersList)
          assertFalse(remote.isStarted)
          assertFalse(root.isAttached(remote))
          console.clearAllFilters()
          console.addFilter(existing)
          addedByHost.stop()

          LogbackRemoteAppender.install(root, RemoteLogSink(fakeAssigner), "DEBUG").use {
            installation.close()
            assertEquals(if (previous == Level.TRACE) Level.TRACE else Level.DEBUG, logger.level)
            assertEquals(1, root.iteratorForAppenders().asSequence().count())
          }
          assertEquals(previous, logger.level)
          assertEquals(listOf(existing), console.copyOfAttachedFiltersList)
        } finally {
          installation.close()
        }
      }
    } finally {
      context.stop()
    }
  }

  @Test
  fun `closing installation preserves a later host level change`() {
    val context = LoggerContext()
    try {
      val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).apply { level = Level.INFO }
      val logger = context.getLogger(RemoteLogSharing.IFED_LOGGER_NAME)
      assertNull(logger.level)
      LogbackRemoteAppender.install(root, RemoteLogSink(fakeAssigner), "DEBUG").use {
        logger.level = Level.ERROR
      }
      assertEquals(Level.ERROR, logger.level)
    } finally {
      context.stop()
    }
  }

  @Test
  fun `log events with MDC are captured`() = runTest(timeout = 5.seconds) {
    setTaskMdc()
    testLogger.info("hello from agent")
    appender.stop() // triggers flush

    assertEquals(1, capturedBatches.size)
    assertEquals("hello from agent", capturedBatches[0].entries[0].message)
  }

  @Test
  fun `log events without MDC are ignored`() = runTest(timeout = 5.seconds) {
    // No MDC set
    testLogger.info("should be ignored")
    appender.stop()

    assertTrue(capturedBatches.isEmpty())
  }

  @Test
  fun `bootstrap entries are forwarded although no task can own them`() = runTest(timeout = 5.seconds) {
    MDC.put(RemoteLogSink.MDC_STAGE, RemoteLogSink.STAGE_BOOTSTRAP)
    MDC.put(RemoteLogSink.MDC_POPULATION, "/test/pop")
    testLogger.info("resolving dependencies")
    appender.stop()

    val batch = capturedBatches.single()
    assertEquals(RemoteLogSink.STAGE_BOOTSTRAP, batch.taskId)
    assertEquals("", batch.agentId)
    assertEquals("/test/pop", batch.population)
    assertEquals("resolving dependencies", batch.entries.single().message)
  }

  @Test
  fun `a task keeps its own ids once the stage marker is gone`() = runTest(timeout = 5.seconds) {
    MDC.put(RemoteLogSink.MDC_STAGE, RemoteLogSink.STAGE_BOOTSTRAP)
    testLogger.info("during bootstrap")
    MDC.clear()
    setTaskMdc()
    testLogger.info("during a round")
    appender.stop()

    assertEquals(setOf(RemoteLogSink.STAGE_BOOTSTRAP, "task-99"), capturedBatches.map { it.taskId }.toSet())
  }

  @Test
  fun `batch contains correct agentId from MDC`() = runTest(timeout = 5.seconds) {
    setTaskMdc(agentId = "my-agent")
    testLogger.info("msg")
    appender.stop()

    assertEquals("my-agent", capturedBatches[0].agentId)
  }

  @Test
  fun `batch contains correct taskId from MDC`() = runTest(timeout = 5.seconds) {
    setTaskMdc(taskId = "my-task")
    testLogger.info("msg")
    appender.stop()

    assertEquals("my-task", capturedBatches[0].taskId)
  }

  @Test
  fun `batch contains correct population from MDC`() = runTest(timeout = 5.seconds) {
    setTaskMdc(population = "/jetbrains/ij")
    testLogger.info("msg")
    appender.stop()

    assertEquals("/jetbrains/ij", capturedBatches[0].population)
  }

  @Test
  fun `batch contains iterationId from MDC`() = runTest(timeout = 5.seconds) {
    setTaskMdc(iterationId = "iter-42")
    testLogger.info("msg")
    appender.stop()

    assertEquals("iter-42", capturedBatches[0].iterationId)
  }

  @Test
  fun `entry level matches log level`() = runTest(timeout = 5.seconds) {
    setTaskMdc()
    testLogger.warn("warning msg")
    appender.stop()

    assertEquals("WARN", capturedBatches[0].entries[0].level)
  }

  @Test
  fun `entry loggerName is set`() = runTest(timeout = 5.seconds) {
    setTaskMdc()
    testLogger.info("msg")
    appender.stop()

    assertEquals("test.agent", capturedBatches[0].entries[0].loggerName)
  }

  @Test
  fun `entry timestamp is set`() = runTest(timeout = 5.seconds) {
    val before = System.currentTimeMillis()
    setTaskMdc()
    testLogger.info("msg")
    appender.stop()
    val after = System.currentTimeMillis()

    val ts = capturedBatches[0].entries[0].timestamp!!
    assertTrue(ts >= before)
    assertTrue(ts <= after + 100)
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
    MDC.put(RemoteLogSink.MDC_TASK_ID, "task-B")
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
    val throwingAssigner = object : AssignerAgentApi {
      override suspend fun assign(request: AgentTaskRequest) = AgentAssignment("", emptyList())
      override suspend fun propose(proposal: AgentProposal) = AgentProposalDecision(proposal, null)
      override suspend fun submit(result: AgentSubmission) = true
      override suspend fun resolveDependencies(request: DependencyResolveRequest) = throw UnsupportedOperationException()
      override suspend fun ingestLogs(batch: AgentLogBatch) { throw RuntimeException("boom") }
      override suspend fun abort(batch: AgentAbortBatch) {}
    }
    val throwAppender = LogbackRemoteAppender(RemoteLogSink(throwingAssigner))
    throwAppender.context = LoggerFactory.getILoggerFactory() as LoggerContext
    throwAppender.start()
    testLogger.addAppender(throwAppender)

    setTaskMdc()
    testLogger.info("msg")
    throwAppender.stop() // should not throw

    testLogger.detachAppender(throwAppender)
  }
}
