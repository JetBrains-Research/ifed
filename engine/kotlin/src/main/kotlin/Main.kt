package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.engine.api.FederateContext
import java.nio.file.Path

fun bs(s: String) = ByteString(s.toByteArray())


@OptIn(ExperimentalSerializationApi::class)
suspend fun main() {
  /*val state = AgentState(5)
  println("Source: $state")

  // Serialize to binary file
  File("/tmp/kotlin.in").writeBytes(ProtoBuf.encodeToByteArray(AgentState.serializer(), state))

  // Deserialize from binary file
  val loaded = ProtoBuf.decodeFromByteArray(AgentState.serializer(), File("/tmp/kotlin.in").readBytes())

  println("Deserialized: $loaded")*/

  val task = ByteString(
    object {}.javaClass.getResourceAsStream("/task.kts")
      ?.bufferedReader()
      ?.readText()
      ?.toByteArray()
      ?: throw IllegalStateException("Could not find task.kts in resources")
  )

  val engine = KotlinAgentEngine()
  engine.federate(
    FederateContext(
      plan = task,
      input = Path.of("/tmp/kotlin.in"),
      output = Path.of("/tmp/kotlin.out"),
      datasets = mapOf(
        "data1" to sequenceOf(bs("1"), bs("2"), bs("3")),
        "data2" to sequenceOf(bs("4"), bs("5"), bs("6"))
      )
    )
  )
}
