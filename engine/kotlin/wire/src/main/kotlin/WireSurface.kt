package org.jetbrains.ifed.engine.kotlin.wire

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.protobuf.schema.ProtoBufSchemaGenerator
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.agent.DiagnoseRequest
import org.jetbrains.ifed.engine.api.agent.DiagnoseResponse
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import java.io.File

// The agent<->server kotlin wire = the FIXED engine envelopes (context types; the dynamic plan state travels as
// separate files by path, not inline). Projected to proto2 so cli.py can classify wire drift with `buf breaking`.
@OptIn(ExperimentalSerializationApi::class)
fun agentServerKotlinWire(): String = ProtoBufSchemaGenerator.generateSchemaText(
  listOf(
    serializer<InitEngineContext>().descriptor,
    serializer<PrepareEngineContext>().descriptor,
    serializer<AggregateEngineContext>().descriptor,
    serializer<FinalizeEngineContext>().descriptor,
    serializer<FederateContext>().descriptor,
    serializer<DiagnoseRequest>().descriptor,
    serializer<DiagnoseResponse>().descriptor,
  )
)

// The ./version surface shape: one `wire` facet holding the proto descriptor (cli.py classifies it via buf).
fun wireSurfaceJson(): String = buildJsonObject {
  putJsonObject("wire") {
    put("kind", "wire")
    put("proto", agentServerKotlinWire())
  }
}.toString()

fun main(args: Array<String>) {
  val json = wireSurfaceJson()
  if (args.isEmpty()) print(json)
  else File(args[0]).apply { parentFile?.mkdirs() }.writeText(json)
}
