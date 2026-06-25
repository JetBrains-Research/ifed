package org.jetbrains.ifed.assigner.core

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.mockk
import io.temporal.client.WorkflowClient
import kotlinx.coroutines.test.runTest
import com.fasterxml.jackson.databind.ObjectMapper
import net.logstash.logback.marker.MapEntriesAppendingMarker
import org.jetbrains.ifed.assigner.api.http.AgentLogBatch
import org.jetbrains.ifed.assigner.api.http.AgentLogEntry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.StringWriter
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("unit")
class LogIngestionTest {

  private lateinit var listAppender: ListAppender<ILoggingEvent>
  private lateinit var agentLogger: Logger
  private lateinit var core: AssignerCore
  private var originalLevel: Level? = null

  @BeforeEach
  fun setUp() {
    agentLogger = LoggerFactory.getLogger("agent.logs") as Logger
    originalLevel = agentLogger.level
    agentLogger.level = Level.TRACE
    listAppender = ListAppender<ILoggingEvent>().also { it.start() }
    agentLogger.addAppender(listAppender)

    val ctx = AssignerCoreContext(
      longPollTimeout = Duration.ofSeconds(30),
      pollerInterval = Duration.ofSeconds(5),
      contributionSizeLimitMb = 100,
      accessTtl = Duration.ofMinutes(10),
    )
    val client = mockk<WorkflowClient>(relaxed = true)
    val dependencies = mockk<DependencyRegistry>(relaxed = true)
    core = AssignerCore(ctx, client, dependencies)
  }

  @AfterEach
  fun tearDown() {
    agentLogger.detachAppender(listAppender)
    agentLogger.level = originalLevel
    core.close()
  }

  private fun makeEntry(
    level: String = "INFO",
    message: String = "test message",
    loggerName: String? = "com.example.Agent",
    timestamp: Long? = 1000L,
  ) = AgentLogEntry(level = level, message = message, loggerName = loggerName, timestamp = timestamp)

  private fun makeBatch(
    agentId: String = "agent-1",
    taskId: String = "task-1",
    population: String = "/test/pop",
    iterationId: String? = "iter-1",
    entries: List<AgentLogEntry> = listOf(makeEntry()),
  ) = AgentLogBatch(
    agentId = agentId,
    taskId = taskId,
    population = population,
    iterationId = iterationId,
    entries = entries,
  )

  private val mapper = ObjectMapper()

  private fun markerFields(event: ILoggingEvent): Map<String, Any?>? {
    val markers = event.markerList ?: return null
    for (marker in markers) {
      if (marker is MapEntriesAppendingMarker) {
        val writer = StringWriter()
        val gen = mapper.factory.createGenerator(writer)
        gen.writeStartObject()
        marker.writeTo(gen)
        gen.writeEndObject()
        gen.close()
        @Suppress("UNCHECKED_CAST")
        return mapper.readValue(writer.toString(), Map::class.java) as Map<String, Any?>
      }
    }
    return null
  }

  @Test
  fun `INFO entry is logged at INFO level`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(level = "INFO", message = "info msg"))))

    assertEquals(1, listAppender.list.size)
    assertEquals(Level.INFO, listAppender.list[0].level)
  }

  @Test
  fun `WARN entry is logged at WARN level`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(level = "WARN", message = "warn msg"))))

    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
  }

  @Test
  fun `ERROR entry is logged at ERROR level`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(level = "ERROR", message = "error msg"))))

    assertEquals(1, listAppender.list.size)
    assertEquals(Level.ERROR, listAppender.list[0].level)
  }

  @Test
  fun `DEBUG entry is logged at DEBUG level`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(level = "DEBUG", message = "debug msg"))))

    assertEquals(1, listAppender.list.size)
    assertEquals(Level.DEBUG, listAppender.list[0].level)
  }

  @Test
  fun `TRACE entry is logged at TRACE level`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(level = "TRACE", message = "trace msg"))))

    assertEquals(1, listAppender.list.size)
    assertEquals(Level.TRACE, listAppender.list[0].level)
  }

  @Test
  fun `unknown level defaults to INFO`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(level = "CUSTOM", message = "custom msg"))))

    assertEquals(1, listAppender.list.size)
    assertEquals(Level.INFO, listAppender.list[0].level)
  }

  @Test
  fun `level matching is case-insensitive`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(level = "warn", message = "lowercase warn"))))

    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
  }

  @Test
  fun `entry message is preserved in log output`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(message = "hello from agent"))))

    assertEquals("hello from agent", listAppender.list[0].formattedMessage)
  }

  @Test
  fun `agentId is attached as structured field`() = runTest {
    core.ingestLogs(makeBatch(agentId = "my-agent-id"))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals("my-agent-id", fields["agentId"])
  }

  @Test
  fun `taskId is attached as structured field`() = runTest {
    core.ingestLogs(makeBatch(taskId = "my-task-id"))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals("my-task-id", fields["taskId"])
  }

  @Test
  fun `population is attached as structured field`() = runTest {
    core.ingestLogs(makeBatch(population = "/jetbrains/ij"))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals("/jetbrains/ij", fields["population"])
  }

  @Test
  fun `iterationId is attached as structured field`() = runTest {
    core.ingestLogs(makeBatch(iterationId = "iter-42"))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals("iter-42", fields["iterationId"])
  }

  @Test
  fun `null iterationId is stored as empty string in structured field`() = runTest {
    core.ingestLogs(makeBatch(iterationId = null))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals("", fields["iterationId"])
  }

  @Test
  fun `agentLogger field is attached from entry loggerName`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(loggerName = "com.example.Trainer"))))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals("com.example.Trainer", fields["agentLogger"])
  }

  @Test
  fun `null loggerName is stored as empty string in structured field`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(loggerName = null))))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals("", fields["agentLogger"])
  }

  @Test
  fun `agentTimestamp field is attached from entry timestamp`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(timestamp = 9876543210L))))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals(9876543210L, (fields["agentTimestamp"] as Number).toLong())
  }

  @Test
  fun `null timestamp is stored as zero in structured field`() = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(timestamp = null))))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals(0, (fields["agentTimestamp"] as Number).toLong())
  }

  @Test
  fun `empty batch produces no log events`() = runTest {
    core.ingestLogs(makeBatch(entries = emptyList()))

    assertTrue(listAppender.list.isEmpty())
  }

  @Test
  fun `multiple entries in batch produce one log event per entry`() = runTest {
    val entries = listOf(
      makeEntry(level = "INFO", message = "first"),
      makeEntry(level = "WARN", message = "second"),
      makeEntry(level = "ERROR", message = "third"),
    )
    core.ingestLogs(makeBatch(entries = entries))

    assertEquals(3, listAppender.list.size)
    assertEquals("first", listAppender.list[0].formattedMessage)
    assertEquals("second", listAppender.list[1].formattedMessage)
    assertEquals("third", listAppender.list[2].formattedMessage)
  }

  @Test
  fun `each entry in batch carries the same batch-level metadata`() = runTest {
    val entries = listOf(
      makeEntry(message = "entry-1"),
      makeEntry(message = "entry-2"),
    )
    core.ingestLogs(makeBatch(agentId = "shared-agent", taskId = "shared-task", entries = entries))

    assertEquals(2, listAppender.list.size)
    for (event in listAppender.list) {
      val fields = markerFields(event)
      assertNotNull(fields)
      assertEquals("shared-agent", fields["agentId"])
      assertEquals("shared-task", fields["taskId"])
    }
  }

  @Test
  fun `log events are emitted to the agent logs logger`() = runTest {
    core.ingestLogs(makeBatch())

    assertEquals(1, listAppender.list.size)
    assertEquals("agent.logs", listAppender.list[0].loggerName)
  }
}
