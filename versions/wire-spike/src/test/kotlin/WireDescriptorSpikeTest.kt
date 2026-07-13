package org.jetbrains.ifed.versions.wirespike

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.schema.ProtoBufSchemaGenerator
import org.jetbrains.ifed.engine.kotlin.common.createSerializer
import java.io.File
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertTrue

// SPIKE: prove IFED's dynamic kotlinx-proto wire (createSerializer, Serializer.kt) projects to a proto
// FileDescriptorSet so `buf breaking` can classify wire drift — the build-vs-buy research's highest-value buy.
// Emits v1.proto/v2.proto under build/wire-spike for protoc/buf. A ctor-param REORDER (source/binary compatible,
// invisible to ABI tools) must surface as a changed field-at-a-tag.
@OptIn(ExperimentalSerializationApi::class)
class WireDescriptorSpikeTest {
  data class PlanV1(val alpha: Int, val beta: String, val gamma: Boolean)
  // v2: alpha<->beta REORDERED (wire break: tags 1/2 swap type) + delta ADDED optional (wire-safe).
  data class PlanV2(val beta: String, val alpha: Int, val gamma: Boolean, val delta: Long? = null)

  private fun proto(kType: KType): String {
    val desc = createSerializer<Any>(kType).descriptor
    val text = ProtoBufSchemaGenerator.generateSchemaText(listOf(desc))
    // createSerializer names the message by qualifiedName; normalize to one name so buf diffs v1↔v2 as the
    // SAME message (a rename would read as add+remove and hide the field-level wire diff).
    return text.replace(Regex("""message [A-Za-z0-9_]+"""), "message Plan")
  }

  @Test
  fun `project dynamic serializer to proto`() {
    val out = File(System.getProperty("ifed.spike.out") ?: "build/wire-spike").apply { mkdirs() }
    val v1 = proto(typeOf<PlanV1>())
    val v2 = proto(typeOf<PlanV2>())
    File(out, "v1.proto").writeText(v1)
    File(out, "v2.proto").writeText(v2)
    println("=== v1.proto ===\n$v1\n=== v2.proto ===\n$v2\n=== wrote ${out.absolutePath} ===")
    assertTrue(v1.contains("message Plan"), "schema generated from the dynamic descriptor")
    assertTrue(v1 != v2, "the reorder must change the projected descriptor")
  }
}
