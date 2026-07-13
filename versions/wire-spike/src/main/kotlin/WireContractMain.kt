package org.jetbrains.ifed.versions.wirespike

import kotlinx.serialization.ExperimentalSerializationApi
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

// The agent-server-kotlin WIRE CONTRACT = the FIXED kotlin engine envelopes (context types carried as opaque
// payloads inside sandbox.proto; the dynamic plan state travels as separate files by path, not inline).
// Projected to proto2 so `buf breaking` classifies wire drift — see docs/dev/contract-versioning.md.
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

fun main(args: Array<String>) {
  val proto = agentServerKotlinWire()
  if (args.isEmpty()) print(proto)
  else File(args[0]).apply { parentFile?.mkdirs() }.writeText(proto)
}
