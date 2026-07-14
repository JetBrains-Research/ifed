package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.serialize.jsonMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue

/** Drives the reporting server over a raw loopback socket, as the Python client does. */
class RunReportingServerTest {
  private val mapper = jsonMapper()

  private class Client(server: RunReportingServer) : AutoCloseable {
    val socket = Socket("127.0.0.1", server.port)
    val input = DataInputStream(socket.getInputStream().buffered())
    val output = DataOutputStream(socket.getOutputStream().buffered())
    override fun close() = socket.close()
  }

  private fun hello(server: RunReportingServer, client: Client, version: List<Int> = listOf(1, 0), token: String = server.token): Map<String, Any?> {
    RunReportFrames.write(out = client.output, mapper = mapper, obj = mapOf(
      "type" to "hello", "version" to version, "token" to token, "pid" to 1234,
    ))
    return RunReportFrames.read(client.input, mapper)
  }

  private fun send(client: Client, frame: Map<String, Any?>): Map<String, Any?> {
    RunReportFrames.write(client.output, mapper, frame)
    return RunReportFrames.read(client.input, mapper)
  }

  @Test
  fun `handshake then acked events with monotonic sequence`() {
    val events = ConcurrentLinkedQueue<Pair<String, Map<String, Any?>>>()
    RunReportingServer(mapper).use { server ->
      server.start(onEvent = { type, ev -> events.add(type to ev); RunReportReply.Ack })
      Client(server).use { client ->
        val ack = hello(server, client)
        assertEquals("hello-ack", ack["type"])

        val r1 = send(client, mapOf("type" to "task-created", "eventId" to "e1", "seq" to 1, "taskId" to "t"))
        assertEquals("ack", r1["type"]); assertEquals("e1", r1["eventId"])
        val r2 = send(client, mapOf("type" to "round-submitted", "eventId" to "e2", "seq" to 2, "round" to 1))
        assertEquals("ack", r2["type"])
        assertEquals(listOf("task-created", "round-submitted"), events.map { it.first })
      }
    }
  }

  @Test
  fun `duplicate event id replays the original ack`() {
    var calls = 0
    RunReportingServer(mapper).use { server ->
      server.start(onEvent = { _, _ -> calls++; RunReportReply.Ack })
      Client(server).use { client ->
        hello(server, client)
        val a = send(client, mapOf("type" to "task-created", "eventId" to "dup", "seq" to 1, "taskId" to "t"))
        val b = send(client, mapOf("type" to "task-created", "eventId" to "dup", "seq" to 1, "taskId" to "t"))
        assertEquals(a, b)
        assertEquals(1, calls, "handler must run once for a duplicate event id")
      }
    }
  }

  @Test
  fun `a nack reason is delivered`() {
    RunReportingServer(mapper).use { server ->
      server.start(onEvent = { _, _ -> RunReportReply.Nack("endpoint-mismatch") })
      Client(server).use { client ->
        hello(server, client)
        val r = send(client, mapOf("type" to "task-create-intent", "eventId" to "e", "seq" to 1))
        assertEquals("nack", r["type"]); assertEquals("endpoint-mismatch", r["reason"])
      }
    }
  }

  @Test
  fun `out-of-order sequence is nacked`() {
    RunReportingServer(mapper).use { server ->
      server.start(onEvent = { _, _ -> RunReportReply.Ack })
      Client(server).use { client ->
        hello(server, client)
        send(client, mapOf("type" to "task-created", "eventId" to "e2", "seq" to 2, "taskId" to "t"))
        val r = send(client, mapOf("type" to "round-submitted", "eventId" to "e1", "seq" to 1))
        assertEquals("nack", r["type"]); assertEquals("out-of-order", r["reason"])
      }
    }
  }

  @Test
  fun `bad token closes the channel`() {
    RunReportingServer(mapper).use { server ->
      server.start(onEvent = { _, _ -> RunReportReply.Ack })
      Client(server).use { client ->
        RunReportFrames.write(client.output, mapper, mapOf("type" to "hello", "version" to listOf(1, 0), "token" to "wrong", "pid" to 1))
        assertThrows(RunReportFrames.FrameChannelClosed::class.java) {
          RunReportFrames.read(client.input, mapper)
        }
      }
    }
  }

  @Test
  fun `version mismatch closes the channel`() {
    RunReportingServer(mapper).use { server ->
      server.start(onEvent = { _, _ -> RunReportReply.Ack })
      Client(server).use { client ->
        RunReportFrames.write(client.output, mapper, mapOf("type" to "hello", "version" to listOf(2, 0), "token" to server.token, "pid" to 1))
        assertThrows(RunReportFrames.FrameChannelClosed::class.java) {
          RunReportFrames.read(client.input, mapper)
        }
      }
    }
  }

  @Test
  fun `metrics are delivered without an ack`() {
    val metrics = ConcurrentLinkedQueue<Map<String, Any?>>()
    RunReportingServer(mapper).use { server ->
      server.start(onEvent = { _, _ -> RunReportReply.Ack }, onMetric = { metrics.add(it) })
      Client(server).use { client ->
        hello(server, client)
        RunReportFrames.write(client.output, mapper, mapOf("type" to "metric", "loss" to 0.5))
        // Then an acked event proves the server kept processing after the unacked metric.
        val r = send(client, mapOf("type" to "task-completed", "eventId" to "e", "seq" to 1, "taskId" to "t"))
        assertEquals("ack", r["type"])
        assertTrue(metrics.any { it["loss"] == 0.5 })
      }
    }
  }
}
