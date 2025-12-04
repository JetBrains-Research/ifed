package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.FederateContext
import java.nio.file.Path
import kotlin.reflect.full.createType

fun bs(s: String) = ByteString(s.toByteArray())

data class MyEvent(
  val num: Int,
  val str: String,
  val bool: Boolean
)

@OptIn(ExperimentalSerializationApi::class)
suspend fun main() {
  val task = ByteString(
    object {}.javaClass.getResourceAsStream("/task.kts")
      ?.bufferedReader()
      ?.readText()
      ?.toByteArray()
      ?: throw IllegalStateException("Could not find task.kts in resources")
  )

  val events = listOf(MyEvent(1, "a", true), MyEvent(2, "b", false)).map {
    val any: Any = it
    val serializer = createSerializer<Any>(any::class.createType())
    val schema = serializer.descriptor.toSchemaMetadata()
    val data = ProtoBuf.encodeToByteArray(serializer, any)
    val wrapped = SchemaWrappedData(schema, data)
    ByteString(ProtoBuf.encodeToByteArray(SchemaWrappedData.serializer(), wrapped))
  }.asSequence()

  val engine = KotlinAgentEngine()
  engine.federate(
    FederateContext(
      plan = task,
      input = Path.of("/tmp/kotlin.in"),
      output = Path.of("/tmp/kotlin.out"),
      datasets = mapOf("data" to events)
    )
  )
}
