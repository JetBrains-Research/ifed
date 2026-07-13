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
import kotlin.test.Test
import kotlin.test.assertTrue

// Emit the REAL agent-server-kotlin wire descriptor: the FIXED kotlin engine envelopes (context types carried
// as opaque payloads inside sandbox.proto). Proves the actual types project — incl. FederateContext's
// Map<String, List<String>> and the nullable fields — to a proto `buf breaking` can classify. Writes
// build/wire-contract/agent-server-kotlin.proto.
@OptIn(ExperimentalSerializationApi::class)
class WireContractGenTest {
  @Test
  fun `emit agent-server-kotlin wire descriptor from the real envelopes`() {
    val descriptors = listOf(
      serializer<InitEngineContext>().descriptor,
      serializer<PrepareEngineContext>().descriptor,
      serializer<AggregateEngineContext>().descriptor,
      serializer<FinalizeEngineContext>().descriptor,
      serializer<FederateContext>().descriptor,
      serializer<DiagnoseRequest>().descriptor,
      serializer<DiagnoseResponse>().descriptor,
    )
    val proto = ProtoBufSchemaGenerator.generateSchemaText(descriptors)
    val out = File(System.getProperty("ifed.wire.out") ?: "build/wire-contract").apply { mkdirs() }
    File(out, "agent-server-kotlin.proto").writeText(proto)
    println("=== agent-server-kotlin.proto ===\n$proto\n=== wrote ${out.absolutePath} ===")
    assertTrue(proto.contains("message InitEngineContext"), "init envelope projected")
    assertTrue(proto.contains("FederateContext"), "federate envelope projected (map/list/nullable)")
  }
}
