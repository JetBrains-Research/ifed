package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import java.io.File
import java.nio.file.Path

@Serializable
data class AgentState(val weights: List<Double>, val bias: Double) {
  companion object {
    @OptIn(ExperimentalSerializationApi::class)
    fun load(path: Path): AgentState = ProtoBuf.decodeFromByteArray(serializer(), path.toFile().readBytes())
  }

  @OptIn(ExperimentalSerializationApi::class)
  fun save(dir: File, name: String = "input.state"): Path {
    val file = dir.resolve(name)
    file.writeBytes(ProtoBuf.encodeToByteArray(serializer(), this))
    return file.toPath()
  }

  @OptIn(ExperimentalSerializationApi::class)
  fun toBytes() = ByteString(ProtoBuf.encodeToByteArray(serializer(), this))
}

@Serializable
data class ServerState(val globalWeights: List<Double>, val round: Int) {
  companion object {
    @OptIn(ExperimentalSerializationApi::class)
    fun load(path: Path): ServerState =
      ProtoBuf.decodeFromByteArray(serializer(), path.toFile().readBytes())
  }

  @OptIn(ExperimentalSerializationApi::class)
  fun save(dir: File): Path {
    val file = dir.resolve("server.state")
    file.writeBytes(ProtoBuf.encodeToByteArray(serializer(), this))
    return file.toPath()
  }
}

@Serializable
data class IntermediateState(val momentum: List<Double>) {
  companion object {
    @OptIn(ExperimentalSerializationApi::class)
    fun load(path: Path): IntermediateState =
      ProtoBuf.decodeFromByteArray(serializer(), path.toFile().readBytes())
  }

  @OptIn(ExperimentalSerializationApi::class)
  fun save(dir: File): Path {
    val file = dir.resolve("inter.state")
    file.writeBytes(ProtoBuf.encodeToByteArray(serializer(), this))
    return file.toPath()
  }
}

@Serializable
data class AggregatedState(val sumWeights: List<Double>, val count: Int) {
  companion object {
    @OptIn(ExperimentalSerializationApi::class)
    fun load(path: Path): AggregatedState =
      ProtoBuf.decodeFromByteArray(serializer(), path.toFile().readBytes())

    @OptIn(ExperimentalSerializationApi::class)
    fun fromBytes(bytes: ByteString): AggregatedState = ProtoBuf.decodeFromByteArray(serializer(), bytes.toByteArray())
  }

  @OptIn(ExperimentalSerializationApi::class)
  fun save(dir: File): Path {
    val file = dir.resolve("aggr.state")
    file.writeBytes(ProtoBuf.encodeToByteArray(serializer(), this))
    return file.toPath()
  }
}
