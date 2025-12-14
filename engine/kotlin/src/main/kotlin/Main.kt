package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.engine.api.FederateContext
import java.nio.file.Path

// todo: remove
@OptIn(ExperimentalSerializationApi::class)
suspend fun main() {
  val task = ByteString(
    object {}.javaClass.getResourceAsStream("/task.kts")
      ?.bufferedReader()
      ?.readText()
      ?.toByteArray()
      ?: throw IllegalStateException("Could not find task.kts in resources")
  )

  val dataset = sequenceOf(DatasetRecord(mapOf("num1" to 1, "num" to 22)))
  val engine = KotlinAgentEngine()
  engine.federate(
    FederateContext(
      plan = task,
      input = Path.of("/tmp/kotlin.in"),
      output = Path.of("/tmp/kotlin.out"),
      getDataset = { name -> if (name == "data") dataset else throw IllegalArgumentException("Dataset '$name' not found") }
    )
  )
}
