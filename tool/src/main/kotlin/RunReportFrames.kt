package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/**
 * Wire codec for the `ifed run` reporting channel, mirrored by Python `ifed._reporting`.
 * Each frame is a 4-byte big-endian length prefix followed by UTF-8 JSON, capped at 64 KiB.
 */
object RunReportFrames {
  const val MAX_FRAME_BYTES = 64 * 1024
  val PROTOCOL_VERSION = listOf(1, 0)

  /** A decoded reporting frame (a JSON object as a map). */
  class MalformedFrameException(message: String) : RuntimeException(message)

  class FrameChannelClosed : RuntimeException("reporting channel closed")

  fun write(out: DataOutputStream, mapper: ObjectMapper, obj: Map<String, Any?>) {
    val raw = mapper.writeValueAsBytes(obj)
    if (raw.size > MAX_FRAME_BYTES) throw MalformedFrameException("frame exceeds $MAX_FRAME_BYTES bytes")
    out.writeInt(raw.size)
    out.write(raw)
    out.flush()
  }

  @Suppress("UNCHECKED_CAST")
  fun read(inp: DataInputStream, mapper: ObjectMapper): Map<String, Any?> {
    val length = try {
      inp.readInt()
    } catch (e: EOFException) {
      throw FrameChannelClosed()
    }
    if (length < 0 || length > MAX_FRAME_BYTES) {
      throw MalformedFrameException("frame length $length out of range")
    }
    val body = ByteArray(length)
    try {
      inp.readFully(body)
    } catch (e: EOFException) {
      throw FrameChannelClosed()
    }
    return try {
      mapper.readValue(body, Map::class.java) as Map<String, Any?>
    } catch (e: Exception) {
      throw MalformedFrameException("frame is not a JSON object: ${e.message}")
    }
  }
}
