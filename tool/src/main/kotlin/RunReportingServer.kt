package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import org.jetbrains.ifed.common.serialize.jsonMapper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import org.slf4j.LoggerFactory

/** A reply to a mandatory reporting event. */
sealed interface RunReportReply {
  data object Ack : RunReportReply
  data class Nack(val reason: String) : RunReportReply
}

/**
 * Loopback capability server for the `ifed run` reporting channel (mirrors the Python
 * `ifed._reporting` client). Binds `127.0.0.1:0` with a one-time token; the child is
 * launched with `IFED_RUN_REPORT=<endpoint>` and `IFED_RUN_TOKEN=<token>`. Accepts a
 * single authenticated connection (the capability), then delivers acknowledged lifecycle
 * events to `onEvent` and unacked metrics to `onMetric`.
 *
 * Frame handling: 4-byte length-prefixed UTF-8 JSON, 64 KiB max; duplicate `eventId`s replay
 * the original ack; a `seq` regression is NACKed; malformed/oversized frames close the channel.
 */
class RunReportingServer(
  private val mapper: ObjectMapper = jsonMapper(),
) : AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(RunReportingServer::class.java)
    private const val ACK_DEDUP_CAP = 1024
  }

  // Bind the IPv4 loopback explicitly (not getLoopbackAddress(), which resolves to ::1 on an
  // IPv6-preferred host) so the advertised 127.0.0.1 endpoint always matches the bound address —
  // the Python child connects to 127.0.0.1 and must not hit a socket listening only on ::1.
  private val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
  val port: Int = serverSocket.localPort
  val endpoint: String = "127.0.0.1:$port"
  val token: String = randomToken()

  @Volatile private var thread: Thread? = null
  @Volatile private var connection: Socket? = null

  /** Accept the single capability connection and serve it on a daemon thread. */
  fun start(
    onEvent: (type: String, event: Map<String, Any?>) -> RunReportReply,
    onMetric: (event: Map<String, Any?>) -> Unit = {},
  ): RunReportingServer {
    val t = Thread({ serve(onEvent, onMetric) }, "ifed-run-reporter")
    t.isDaemon = true
    thread = t
    t.start()
    return this
  }

  private fun serve(
    onEvent: (String, Map<String, Any?>) -> RunReportReply,
    onMetric: (Map<String, Any?>) -> Unit,
  ) {
    val socket = try {
      serverSocket.accept()
    } catch (e: Exception) {
      return // closed before the child connected
    }
    connection = socket
    // Once connected, stop accepting: the single connection is the capability.
    try {
      serverSocket.close()
    } catch (e: Exception) {
      // ignore
    }
    socket.use {
      val input = DataInputStream(it.getInputStream().buffered())
      val output = DataOutputStream(it.getOutputStream().buffered())
      if (!handshake(input, output)) return
      val acked = object : LinkedHashMap<String, Map<String, Any?>>(64, 0.75f, false) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Map<String, Any?>>) = size > ACK_DEDUP_CAP
      }
      var lastSeq = 0L
      while (true) {
        val frame = try {
          RunReportFrames.read(input, mapper)
        } catch (e: RunReportFrames.FrameChannelClosed) {
          return
        } catch (e: RunReportFrames.MalformedFrameException) {
          log.warn("Closing reporting channel: {}", e.message)
          return
        }
        val type = frame["type"] as? String ?: return
        if (type == "metric") {
          try { onMetric(frame) } catch (e: Exception) { log.debug("metric handler error: {}", e.message) }
          continue
        }
        val eventId = frame["eventId"] as? String ?: run {
          log.warn("Closing reporting channel: event without eventId")
          return
        }
        // Replay the original reply for a duplicate event id.
        acked[eventId]?.let { replay ->
          RunReportFrames.write(output, mapper, replay)
          continue
        }
        val seq = (frame["seq"] as? Number)?.toLong()
        if (seq != null) {
          if (seq <= lastSeq) {
            RunReportFrames.write(output, mapper, mapOf("type" to "nack", "eventId" to eventId, "reason" to "out-of-order"))
            continue
          }
          lastSeq = seq
        }
        val reply = try {
          onEvent(type, frame)
        } catch (e: Exception) {
          log.warn("reporting event handler threw for {}: {}", type, e.message)
          RunReportReply.Nack("handler-error")
        }
        val replyFrame = when (reply) {
          is RunReportReply.Ack -> mapOf("type" to "ack", "eventId" to eventId)
          is RunReportReply.Nack -> mapOf("type" to "nack", "eventId" to eventId, "reason" to reply.reason)
        }
        acked[eventId] = replyFrame
        RunReportFrames.write(output, mapper, replyFrame)
      }
    }
  }

  private fun handshake(input: DataInputStream, output: DataOutputStream): Boolean {
    val hello = try {
      RunReportFrames.read(input, mapper)
    } catch (e: Exception) {
      return false
    }
    if (hello["type"] != "hello") return false
    val presented = hello["token"] as? String
    if (presented == null || !constantTimeEquals(presented, token)) {
      log.warn("Rejecting reporting connection: bad token")
      return false
    }
    @Suppress("UNCHECKED_CAST")
    val clientVersion = (hello["version"] as? List<Any?>)?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()
    if (clientVersion.firstOrNull() != RunReportFrames.PROTOCOL_VERSION[0]) {
      log.warn("Rejecting reporting connection: version {}", clientVersion)
      return false
    }
    RunReportFrames.write(output, mapper, mapOf("type" to "hello-ack", "version" to RunReportFrames.PROTOCOL_VERSION))
    return true
  }

  override fun close() {
    try { serverSocket.close() } catch (e: Exception) { /* ignore */ }
    try { connection?.close() } catch (e: Exception) { /* ignore */ }
    thread?.interrupt()
  }

  private fun randomToken(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
  }

  private fun constantTimeEquals(a: String, b: String): Boolean {
    val ab = a.toByteArray()
    val bb = b.toByteArray()
    if (ab.size != bb.size) return false
    var result = 0
    for (i in ab.indices) result = result or (ab[i].toInt() xor bb[i].toInt())
    return result == 0
  }
}
