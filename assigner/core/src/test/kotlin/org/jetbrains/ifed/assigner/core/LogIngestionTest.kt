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
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.slf4j.LoggerFactory
import java.io.StringWriter
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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

  @ParameterizedTest(name = "level={0} -> {1}")
  @CsvSource(
    "INFO,  INFO",
    "WARN,  WARN",
    "ERROR, ERROR",
    "DEBUG, DEBUG",
    "TRACE, TRACE",
    "warn,  WARN",      // case-insensitive
    "CUSTOM, INFO",     // unknown level falls back to INFO
  )
  fun `entry level maps to logback level`(input: String, expectedLevel: String) = runTest {
    core.ingestLogs(makeBatch(entries = listOf(makeEntry(level = input))))

    assertEquals(1, listAppender.list.size)
    assertEquals(Level.valueOf(expectedLevel), listAppender.list[0].level)
  }

  @Test
  fun `batch is logged with all batch and entry fields exposed via structured marker`() = runTest {
    core.ingestLogs(
      makeBatch(
        agentId = "my-agent-id",
        taskId = "my-task-id",
        population = "/jetbrains/ij",
        iterationId = "iter-42",
        entries = listOf(makeEntry(message = "hello from agent",
                                   loggerName = "com.example.Trainer",
                                   timestamp = 9_876_543_210L)),
      )
    )

    assertEquals(1, listAppender.list.size)
    val event = listAppender.list[0]
    assertEquals("hello from agent", event.formattedMessage)
    assertEquals("agent.logs", event.loggerName)

    val fields = markerFields(event)
    assertNotNull(fields)
    assertEquals("my-agent-id", fields["agentId"])
    assertEquals("my-task-id", fields["taskId"])
    assertEquals("/jetbrains/ij", fields["population"])
    assertEquals("iter-42", fields["iterationId"])
    assertEquals("com.example.Trainer", fields["agentLogger"])
    assertEquals(9_876_543_210L, (fields["agentTimestamp"] as Number).toLong())
  }

  @Test
  fun `null optional fields are stored as documented defaults`() = runTest {
    core.ingestLogs(makeBatch(
      iterationId = null,
      entries = listOf(makeEntry(loggerName = null, timestamp = null))
    ))

    val fields = markerFields(listAppender.list[0])
    assertNotNull(fields)
    assertEquals("", fields["iterationId"])     // null → ""
    assertEquals("", fields["agentLogger"])     // null → ""
    assertEquals(0, (fields["agentTimestamp"] as Number).toLong())  // null → 0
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
    core.ingestLogs(
      makeBatch(
        agentId = "shared-agent",
        taskId = "shared-task",
        entries = listOf(makeEntry(message = "entry-1"), makeEntry(message = "entry-2")),
      )
    )

    assertEquals(2, listAppender.list.size)
    for (event in listAppender.list) {
      val fields = markerFields(event)
      assertNotNull(fields)
      assertEquals("shared-agent", fields["agentId"])
      assertEquals("shared-task", fields["taskId"])
    }
  }
}
